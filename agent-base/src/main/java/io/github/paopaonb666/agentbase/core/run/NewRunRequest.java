package io.github.paopaonb666.agentbase.core.run;

/**
 * 创建 run 的请求（W1；W4 {@code POST /v1/runs} 映射到本记录）。
 * W7/W10 扩展 tenantId/parentRunId/rootRunId/agentId。
 */
public record NewRunRequest(
        String runId,
        String userId,
        String module,
        String graphModule,
        String threadId,
        RunKind kind,
        String mode,
        String profile,
        String turnNodeId,
        String tenantId,
        String parentRunId,
        String rootRunId,
        String agentId) {

    public NewRunRequest(String runId, String userId, String module, String graphModule,
                         String threadId, RunKind kind, String mode, String profile,
                         String turnNodeId) {
        this(runId, userId, module, graphModule, threadId, kind, mode, profile, turnNodeId,
                "default", "", "", "");
    }

    public NewRunRequest {
        if (runId == null || runId.isEmpty()) {
            runId = RunIds.newRunId();
        }
        if (runId.length() > 36) {
            throw new IllegalArgumentException("runId 超过 CHAR(36): " + runId);
        }
        if (userId == null || userId.isEmpty()) {
            throw new IllegalArgumentException("userId 不能为空");
        }
        if (module == null || module.isEmpty()) {
            throw new IllegalArgumentException("module 不能为空");
        }
        if (graphModule == null || graphModule.isEmpty()) {
            throw new IllegalArgumentException("graphModule 不能为空");
        }
        if (threadId == null || threadId.isEmpty()) {
            throw new IllegalArgumentException("threadId 不能为空");
        }
        if (kind == null) {
            kind = RunKind.INVOKE;
        }
        if (mode == null || mode.isEmpty()) {
            mode = "chat";
        }
        if (profile == null || profile.isEmpty()) {
            profile = "main";
        }
        if (tenantId == null || tenantId.isBlank()) {
            tenantId = "default";
        }
        if (parentRunId == null) parentRunId = "";
        if (rootRunId == null) rootRunId = "";
        if (agentId == null) agentId = "";
    }

    public static NewRunRequest of(String userId, String module, String graphModule,
                                   String threadId) {
        return new NewRunRequest(null, userId, module, graphModule, threadId,
                RunKind.INVOKE, "chat", "main", null);
    }
}
