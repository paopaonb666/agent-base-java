package io.github.paopaonb666.agentbase.client;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/** Agent-base 轻量 Java 客户端（JDK HttpClient，无第三方依赖；覆盖治理/回放/隐私/Run 主端点）。 */
public final class AgentBaseClient {

    public static final class AgentBaseError extends RuntimeException {
        private final int status;
        private final String body;

        public AgentBaseError(int status, String body) {
            super("agent-base HTTP " + status + ": " + body);
            this.status = status;
            this.body = body;
        }

        public int status() { return status; }
        public String body() { return body; }
    }

    private final String apiUrl;
    private final String userId;
    private final HttpClient http;

    public AgentBaseClient(String apiUrl, String userId) {
        this.apiUrl = apiUrl == null ? "" : apiUrl.replaceAll("/+$", "");
        this.userId = userId;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    public AgentBaseClient(String apiUrl) {
        this(apiUrl, null);
    }

    private HttpRequest.Builder builder(String path) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(apiUrl + path))
                .timeout(Duration.ofSeconds(120))
                .header("Content-Type", "application/json");
        if (userId != null && !userId.isBlank()) {
            b.header("X-User-Id", userId);
        }
        return b;
    }

    private String send(String method, String path, String json) {
        try {
            HttpRequest.BodyPublisher publisher = json == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(json);
            HttpRequest request = builder(path).method(method, publisher).build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new AgentBaseError(response.statusCode(), response.body());
            }
            return response.body();
        } catch (AgentBaseError e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("request interrupted", e);
        } catch (Exception e) {
            throw new IllegalStateException("agent-base request failed: " + e.getMessage(), e);
        }
    }

    public String health() { return send("GET", "/health", null); }
    public String createRun(String json) { return send("POST", "/v1/runs", json); }
    public String getRun(String runId) { return send("GET", "/v1/runs/" + enc(runId), null); }
    public String cancelRun(String runId) { return send("POST", "/v1/runs/" + enc(runId) + "/cancel", "{}"); }
    public String resumeRun(String runId) { return send("POST", "/v1/runs/" + enc(runId) + "/resume", "{}"); }
    public String replayRun(String runId) { return send("GET", "/v1/runs/" + enc(runId) + "/replay", null); }
    public String runDiagnostics(String runId) { return send("GET", "/v1/runs/" + enc(runId) + "/diagnostics", null); }
    public String forkRun(String runId, String mode) { return send("POST", "/v1/runs/" + enc(runId) + "/fork", "{\"mode\":\"" + mode + "\"}"); }
    public String runToolCalls(String runId) { return send("GET", "/v1/runs/" + enc(runId) + "/tool-calls", null); }
    public String runApprovals(String runId) { return send("GET", "/v1/runs/" + enc(runId) + "/approvals", null); }
    public String decideRunApproval(String runId, String callId, String decision) {
        return send("POST", "/v1/runs/" + enc(runId) + "/approvals/" + enc(callId), "{\"decision\":\"" + decision + "\"}");
    }
    public String runUsage(String runId) { return send("GET", "/v1/runs/" + enc(runId) + "/usage", null); }
    public String usage(String groupBy) {
        String qs = groupBy == null || groupBy.isBlank() ? "" : "?group_by=" + enc(groupBy);
        return send("GET", "/v1/usage" + qs, null);
    }
    public String auditEvents(int limit) { return send("GET", "/v1/audit/events?limit=" + limit, null); }
    public String verifyAudit() { return send("GET", "/v1/audit/verify", null); }
    public String auditExport() { return send("GET", "/v1/audit/events/export", null); }
    public String privacyExport() { return send("GET", "/v1/privacy/export", null); }
    public String privacyErase() { return send("POST", "/v1/privacy/erase", "{}"); }
    public String memories(String queryUserId) {
        return send("GET", "/v1/memory?user_id=" + enc(queryUserId == null ? "default" : queryUserId), null);
    }

    /** 调用 agent 并消费完整 SSE 文本（每帧按空行分隔）。 */
    public String invokeAgent(String module, String json) {
        try {
            HttpRequest request = builder("/v1/agents/" + enc(module) + "/invoke")
                    .header("Accept", "text/event-stream")
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new AgentBaseError(response.statusCode(), response.body());
            }
            return response.body();
        } catch (AgentBaseError e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("invoke interrupted", e);
        } catch (Exception e) {
            throw new IllegalStateException("invoke failed: " + e.getMessage(), e);
        }
    }

    private static String enc(String value) {
        return java.net.URLEncoder.encode(value == null ? "" : value, java.nio.charset.StandardCharsets.UTF_8);
    }
}
