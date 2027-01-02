export interface AgentBaseClientOptions {
  apiUrl: string;
  userId?: string;
  headers?: Record<string, string>;
  fetchImpl?: typeof fetch;
}

export interface AgentBaseEvent {
  type: string;
  [key: string]: unknown;
}

export class AgentBaseError extends Error {
  constructor(public status: number, public body: string) {
    super(`agent-base HTTP ${status}: ${body}`);
  }
}

export class AgentBaseClient {
  private readonly apiUrl: string;
  private readonly userId?: string;
  private readonly extraHeaders: Record<string, string>;
  private readonly fetchImpl: typeof fetch;

  constructor(options: AgentBaseClientOptions) {
    this.apiUrl = options.apiUrl.replace(/\/+$/, "");
    this.userId = options.userId;
    this.extraHeaders = options.headers ?? {};
    this.fetchImpl = options.fetchImpl ?? fetch;
  }

  private headers(extra: Record<string, string> = {}): Record<string, string> {
    return {
      "Content-Type": "application/json",
      ...(this.userId ? { "X-User-Id": this.userId } : {}),
      ...this.extraHeaders,
      ...extra,
    };
  }

  private async request<T>(method: string, path: string, body?: unknown, signal?: AbortSignal): Promise<T> {
    const response = await this.fetchImpl(`${this.apiUrl}${path}`, {
      method,
      headers: this.headers(),
      body: body === undefined ? undefined : JSON.stringify(body),
      signal,
    });
    if (!response.ok) throw new AgentBaseError(response.status, await response.text());
    const text = await response.text();
    return (text ? JSON.parse(text) : {}) as T;
  }

  health(): Promise<Record<string, unknown>> {
    return this.request("GET", "/health");
  }

  createRun(body: Record<string, unknown>, signal?: AbortSignal): Promise<Record<string, unknown>> {
    return this.request("POST", "/v1/runs", body, signal);
  }

  getRun(runId: string, signal?: AbortSignal): Promise<Record<string, unknown>> {
    return this.request("GET", `/v1/runs/${encodeURIComponent(runId)}`, undefined, signal);
  }

  cancelRun(runId: string, signal?: AbortSignal): Promise<Record<string, unknown>> {
    return this.request("POST", `/v1/runs/${encodeURIComponent(runId)}/cancel`, {}, signal);
  }

  resumeRun(runId: string, signal?: AbortSignal): Promise<Record<string, unknown>> {
    return this.request("POST", `/v1/runs/${encodeURIComponent(runId)}/resume`, {}, signal);
  }

  replayRun(runId: string, signal?: AbortSignal): Promise<Record<string, unknown>> {
    return this.request("GET", `/v1/runs/${encodeURIComponent(runId)}/replay`, undefined, signal);
  }

  runDiagnostics(runId: string, signal?: AbortSignal): Promise<Record<string, unknown>> {
    return this.request("GET", `/v1/runs/${encodeURIComponent(runId)}/diagnostics`, undefined, signal);
  }

  forkRun(runId: string, mode: "recorded" | "live" = "recorded", message?: string, signal?: AbortSignal): Promise<Record<string, unknown>> {
    return this.request("POST", `/v1/runs/${encodeURIComponent(runId)}/fork`, { mode, ...(message ? { message } : {}) }, signal);
  }

  runToolCalls(runId: string, signal?: AbortSignal): Promise<Record<string, unknown>> {
    return this.request("GET", `/v1/runs/${encodeURIComponent(runId)}/tool-calls`, undefined, signal);
  }

  runApprovals(runId: string, signal?: AbortSignal): Promise<Record<string, unknown>> {
    return this.request("GET", `/v1/runs/${encodeURIComponent(runId)}/approvals`, undefined, signal);
  }

  decideRunApproval(runId: string, callId: string, decision: "approve" | "reject", comment?: string, signal?: AbortSignal): Promise<Record<string, unknown>> {
    return this.request("POST", `/v1/runs/${encodeURIComponent(runId)}/approvals/${encodeURIComponent(callId)}`, { decision, ...(comment ? { comment } : {}) }, signal);
  }

  runUsage(runId: string, signal?: AbortSignal): Promise<Record<string, unknown>> {
    return this.request("GET", `/v1/runs/${encodeURIComponent(runId)}/usage`, undefined, signal);
  }

  usage(params: { since?: string; until?: string; groupBy?: "day" | "model" | "provider"; tz?: string } = {}, signal?: AbortSignal): Promise<Record<string, unknown>> {
    const qs = new URLSearchParams();
    if (params.since) qs.set("since", params.since);
    if (params.until) qs.set("until", params.until);
    if (params.groupBy) qs.set("group_by", params.groupBy);
    if (params.tz) qs.set("tz", params.tz);
    const suffix = qs.toString() ? `?${qs.toString()}` : "";
    return this.request("GET", `/v1/usage${suffix}`, undefined, signal);
  }

  auditEvents(limit = 50, signal?: AbortSignal): Promise<Record<string, unknown>> {
    return this.request("GET", `/v1/audit/events?limit=${limit}`, undefined, signal);
  }

  verifyAudit(signal?: AbortSignal): Promise<Record<string, unknown>> {
    return this.request("GET", "/v1/audit/verify", undefined, signal);
  }

  privacyExport(signal?: AbortSignal): Promise<Record<string, unknown>> {
    return this.request("GET", "/v1/privacy/export", undefined, signal);
  }

  privacyErase(signal?: AbortSignal): Promise<Record<string, unknown>> {
    return this.request("POST", "/v1/privacy/erase", {}, signal);
  }

  memories(userId?: string, signal?: AbortSignal): Promise<Record<string, unknown>> {
    const uid = userId ?? this.userId ?? "default";
    return this.request("GET", `/v1/memory?user_id=${encodeURIComponent(uid)}`, undefined, signal);
  }

  async *invokeAgent(module: string, body: Record<string, unknown>, signal?: AbortSignal): AsyncGenerator<AgentBaseEvent> {
    const response = await this.fetchImpl(`${this.apiUrl}/v1/agents/${encodeURIComponent(module)}/invoke`, {
      method: "POST",
      headers: this.headers({ Accept: "text/event-stream" }),
      body: JSON.stringify(body),
      signal,
    });
    if (!response.ok) throw new AgentBaseError(response.status, await response.text());
    if (!response.body) return;
    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    let buffer = "";
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
      let idx;
      while ((idx = buffer.indexOf("\n\n")) >= 0) {
        const frame = buffer.slice(0, idx);
        buffer = buffer.slice(idx + 2);
        const parsed = parseSseFrame(frame);
        if (parsed) yield parsed;
      }
    }
    const tail = parseSseFrame(buffer);
    if (tail) yield tail;
  }
}

export function parseSseFrame(frame: string): AgentBaseEvent | null {
  let event = "";
  const data: string[] = [];
  for (const line of frame.split("\n")) {
    if (line.startsWith("event:")) event = line.slice(6).trim();
    else if (line.startsWith("data:")) data.push(line.slice(5).trim());
  }
  if (!event || data.length === 0) return null;
  try {
    const parsed = JSON.parse(data.join("\n")) as Record<string, unknown>;
    return { ...parsed, type: typeof parsed.type === "string" ? parsed.type : event };
  } catch {
    return { type: event, data: data.join("\n") };
  }
}
