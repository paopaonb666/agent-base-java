package io.github.paopaonb666.agentbase.extensions.toollog;

import java.util.List;
import java.util.Map;

/**
 * 工具调用审计记录（M5 可观测）：成功、超时、异常全量落库。
 *
 * <p>W11 扩展：租户/run/策略/审批/沙箱/参数与结果摘要/重试次数/错误码，
 * 支持按 run 查询、按 call_id 查询与 JSONL 导出。
 */
public final class ToolCallRecord {

    public static final int RESULT_MAX_CHARS = 4000;
    public static final int ARGS_MAX_CHARS = 2000;
    public static final int ERROR_MAX_CHARS = 500;
    public static final int MEMORY_MAX_RECORDS = 1000;

    private final String callId;
    private final String tool;
    private final String status;
    private final String argsJson;
    private final String resultText;
    private final String errorText;
    private final long durationMs;
    private final String threadId;
    private final String module;
    private final String requestId;
    private final long createdAtMillis;
    private final String tenantId;
    private final String runId;
    private final String policyDecision;
    private final String approvalId;
    private final String sandboxId;
    private final String argsDigest;
    private final String resultDigest;
    private final int attempt;
    private final String errorCode;

    public ToolCallRecord(String callId, String tool, String status, String argsJson,
                          String resultText, String errorText, long durationMs,
                          String threadId, String module, String requestId) {
        this(callId, tool, status, argsJson, resultText, errorText, durationMs,
                threadId, module, requestId, System.currentTimeMillis());
    }

    public ToolCallRecord(String callId, String tool, String status, String argsJson,
                          String resultText, String errorText, long durationMs,
                          String threadId, String module, String requestId,
                          long createdAtMillis) {
        this(callId, tool, status, argsJson, resultText, errorText, durationMs,
                threadId, module, requestId, createdAtMillis,
                "default", "", "", "", "", "", "", 1, "");
    }

    public ToolCallRecord(String callId, String tool, String status, String argsJson,
                          String resultText, String errorText, long durationMs,
                          String threadId, String module, String requestId,
                          long createdAtMillis, String tenantId, String runId,
                          String policyDecision, String approvalId, String sandboxId,
                          String argsDigest, String resultDigest, int attempt,
                          String errorCode) {
        this.callId = callId == null ? "" : callId;
        this.tool = tool == null ? "" : tool;
        this.status = status == null ? "" : status;
        this.argsJson = argsJson == null ? "" : argsJson;
        this.resultText = resultText == null ? "" : resultText;
        this.errorText = errorText == null ? "" : errorText;
        this.durationMs = durationMs;
        this.threadId = threadId == null ? "" : threadId;
        this.module = module == null ? "" : module;
        this.requestId = requestId == null ? "" : requestId;
        this.createdAtMillis = createdAtMillis;
        this.tenantId = tenantId == null || tenantId.isBlank() ? "default" : tenantId;
        this.runId = runId == null ? "" : runId;
        this.policyDecision = policyDecision == null ? "" : policyDecision;
        this.approvalId = approvalId == null ? "" : approvalId;
        this.sandboxId = sandboxId == null ? "" : sandboxId;
        this.argsDigest = argsDigest == null ? "" : argsDigest;
        this.resultDigest = resultDigest == null ? "" : resultDigest;
        this.attempt = attempt;
        this.errorCode = errorCode == null ? "" : errorCode;
    }

    public String callId() { return callId; }
    public String tool() { return tool; }
    public String status() { return status; }
    public String argsJson() { return argsJson; }
    public String resultText() { return resultText; }
    public String errorText() { return errorText; }
    public long durationMs() { return durationMs; }
    public String threadId() { return threadId; }
    public String module() { return module; }
    public String requestId() { return requestId; }
    public long createdAtMillis() { return createdAtMillis; }
    public String tenantId() { return tenantId; }
    public String runId() { return runId; }
    public String policyDecision() { return policyDecision; }
    public String approvalId() { return approvalId; }
    public String sandboxId() { return sandboxId; }
    public String argsDigest() { return argsDigest; }
    public String resultDigest() { return resultDigest; }
    public int attempt() { return attempt; }
    public String errorCode() { return errorCode; }

    /** HTTP 端点的序列化视图（args 解析为对象；error 空串转 null）。 */
    public Map<String, Object> asDict() {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("call_id", callId);
        out.put("tool", tool);
        out.put("status", status);
        out.put("args", loadsOrRaw(argsJson));
        out.put("result", resultText);
        out.put("error", errorText.isEmpty() ? null : errorText);
        out.put("duration_ms", durationMs);
        out.put("thread_id", threadId);
        out.put("module", module);
        out.put("request_id", requestId);
        out.put("tenant_id", tenantId);
        out.put("run_id", runId);
        out.put("policy_decision", policyDecision);
        out.put("approval_id", approvalId);
        out.put("sandbox_id", sandboxId);
        out.put("args_digest", argsDigest);
        out.put("result_digest", resultDigest);
        out.put("attempt", attempt);
        out.put("error_code", errorCode);
        return out;
    }

    public static Object loadsOrRaw(String text) {
        if (text == null || text.isEmpty()) {
            return new java.util.LinkedHashMap<String, Object>();
        }
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readValue(text, Object.class);
        } catch (Exception e) {
            return text;
        }
    }

    /** 旧 10 列行查询结果 → asDict 同构视图。 */
    public static Map<String, Object> rowToDict(Object[] row) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("call_id", row[0]);
        out.put("thread_id", row[1]);
        out.put("module", row[2]);
        out.put("request_id", row[3]);
        out.put("tool", row[4]);
        out.put("args", loadsOrRaw((String) row[5]));
        out.put("result", row[6]);
        out.put("status", row[7]);
        out.put("error", row[8] == null || String.valueOf(row[8]).isEmpty() ? null : row[8]);
        out.put("duration_ms", row[9]);
        return out;
    }

    /** W11 全列行视图（列顺序与 ToolCallLoggers.FULL_SELECT_COLUMNS 对齐）。 */
    public static Map<String, Object> rowToDictFull(Object[] row) {
        Map<String, Object> out = rowToDict(row);
        out.put("tenant_id", row.length > 10 ? row[10] : "default");
        out.put("run_id", row.length > 11 ? row[11] : "");
        out.put("policy_decision", row.length > 12 ? row[12] : "");
        out.put("approval_id", row.length > 13 ? row[13] : "");
        out.put("sandbox_id", row.length > 14 ? row[14] : "");
        out.put("args_digest", row.length > 15 ? row[15] : "");
        out.put("result_digest", row.length > 16 ? row[16] : "");
        out.put("attempt", row.length > 17 ? row[17] : 1);
        out.put("error_code", row.length > 18 ? row[18] : "");
        return out;
    }

    public static final List<String> INSERT_COLUMNS = List.of(
            "call_id", "thread_id", "module", "request_id", "tool",
            "args_json", "result_text", "status", "error_text", "duration_ms", "created_at",
            "tenant_id", "run_id", "policy_decision", "approval_id", "sandbox_id",
            "args_digest", "result_digest", "attempt", "error_code");
}
