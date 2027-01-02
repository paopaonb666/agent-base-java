package io.github.paopaonb666.agentbase.core.debug;

import io.github.paopaonb666.agentbase.core.audit.AuditEvent;
import io.github.paopaonb666.agentbase.core.audit.AuditService;
import io.github.paopaonb666.agentbase.core.run.NewRunRequest;
import io.github.paopaonb666.agentbase.core.run.RunInput;
import io.github.paopaonb666.agentbase.core.run.RunKind;
import io.github.paopaonb666.agentbase.core.run.RunRecord;
import io.github.paopaonb666.agentbase.core.run.RunService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 调试/重放：按 run 汇总运行数据、审计事件，提供只读 bundle、诊断与 recorded fork（注入 RunService 时生成可执行真实 run）。 */
public final class ReplayService {

    /** 可选运行数据来源；未注入时仅返回审计事件（兼容旧调用）。 */
    public interface DataSource {
        default Object run(String runId) { return null; }
        default Object input(String runId) { return null; }
        default List<?> events(String runId) { return List.of(); }
        default List<?> usage(String runId) { return List.of(); }
        default List<Map<String, Object>> toolCalls(String runId) { return List.of(); }
        default List<?> approvals(String runId) { return List.of(); }
    }

    private static final DataSource EMPTY = new DataSource() {};

    private final AuditService audit;
    private final DataSource data;
    private final RunService runService;

    public ReplayService(AuditService audit) {
        this(audit, EMPTY);
    }

    public ReplayService(AuditService audit, DataSource data) {
        this(audit, data, null);
    }

    public ReplayService(AuditService audit, DataSource data, RunService runService) {
        this.audit = audit;
        this.data = data == null ? EMPTY : data;
        this.runService = runService;
    }

    public ReplayBundle bundle(String tenantId, String runId) {
        List<AuditEvent> matched = new ArrayList<>();
        for (AuditEvent e : audit.listAll(tenantId)) {
            if (runId.equals(e.resourceId()) || e.payloadJson().contains("\"run_id\":\"" + runId + "\"")) {
                matched.add(e);
            }
        }
        Object run = data.run(runId);
        Object input = data.input(runId);
        List<?> events = data.events(runId);
        List<?> usage = data.usage(runId);
        List<Map<String, Object>> toolCalls = data.toolCalls(runId);
        List<?> approvals = data.approvals(runId);
        Map<String, Object> diagnostics = diagnostics(runId, run, events, usage, toolCalls, approvals, matched);
        return new ReplayBundle(runId, tenantId, List.copyOf(matched), true,
                run, input, events, usage, toolCalls, approvals, diagnostics);
    }

    public Map<String, Object> diagnostics(String tenantId, String runId) {
        return bundle(tenantId, runId).diagnostics();
    }

    private Map<String, Object> diagnostics(String runId, Object run, List<?> events,
                                            List<?> usage, List<Map<String, Object>> toolCalls,
                                            List<?> approvals, List<AuditEvent> auditEvents) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("run_id", runId);
        out.put("run", run);
        out.put("events", events == null ? 0 : events.size());
        out.put("usage_records", usage == null ? 0 : usage.size());
        out.put("tool_calls", toolCalls == null ? 0 : toolCalls.size());
        out.put("approvals", approvals == null ? 0 : approvals.size());
        out.put("audit_events", auditEvents == null ? 0 : auditEvents.size());
        long failedTools = toolCalls == null ? 0 : toolCalls.stream()
                .filter(m -> !"ok".equals(String.valueOf(m.get("status")))).count();
        out.put("failed_tool_calls", failedTools);
        long totalTokens = 0;
        if (usage != null) {
            for (Object item : usage) {
                if (item instanceof io.github.paopaonb666.agentbase.core.run.UsageRecord u) {
                    totalTokens += u.totalTokens();
                }
            }
        }
        out.put("total_tokens", totalTokens);
        return out;
    }

    public Map<String, Object> forkRecorded(String tenantId, String runId, String newRunId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("run_id", newRunId);
        out.put("forked_from", runId);
        out.put("mode", "recorded");
        out.put("tenant_id", tenantId);
        out.put("status", "recorded");
        out.put("side_effects", "replayed-from-record");
        // P1-7：注入 RunService 时把 recorded fork 落成真实 queued run
        // （克隆原输入；由 worker/executor 正常 claim 执行），并写审计链关联。
        if (runService != null && data.run(runId) instanceof RunRecord original) {
            RunInput input = data.input(runId) instanceof RunInput originalInput
                    ? new RunInput(newRunId, originalInput.message(), originalInput.attachments(),
                            originalInput.parentNodeId(), originalInput.regenerate())
                    : new RunInput(newRunId, "", List.of(), null, false);
            String forkThread = io.github.paopaonb666.agentbase.core.run.RunIds
                    .forkThreadId(original.module(), newRunId);
            NewRunRequest request = new NewRunRequest(
                    newRunId, original.userId(), original.module(), original.graphModule(),
                    forkThread, RunKind.INVOKE, original.mode(), original.profile(), null,
                    tenantId, original.runId(), original.runId(), original.agentId());
            RunRecord created = runService.createRun(request, input);
            out.put("status", created.status().wire());
            out.put("side_effects", "recorded-run-created");
            out.put("thread_id", created.threadId());
            out.put("run", created);
        }
        audit.record(tenantId, "system", "replay.fork", "run", newRunId,
                "{\"forked_from\":\"" + runId + "\",\"mode\":\"recorded\"}");
        return out;
    }
}
