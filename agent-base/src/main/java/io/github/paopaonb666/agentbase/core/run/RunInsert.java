package io.github.paopaonb666.agentbase.core.run;

/**
 * 新建 run 的插入参数（W1）：只包含创建时确定的列；attempt/lease_epoch/
 * last_seq/dispatch_seq/busy_retries/events_pruned_before_seq 由存储默认 0，
 * created_at/updated_at/queued_at 由数据库 NOW(6) 生成。
 *
 * <p>W7/W10 扩展 tenantId/parentRunId/rootRunId/agentId。
 */
public record RunInsert(
        String runId,
        String userId,
        String module,
        String graphModule,
        String threadId,
        RunKind kind,
        String mode,
        String profile,
        String resumeOf,
        String turnNodeId,
        String tenantId,
        String parentRunId,
        String rootRunId,
        String agentId) {

    public RunInsert(String runId, String userId, String module, String graphModule,
                     String threadId, RunKind kind, String mode, String profile,
                     String resumeOf, String turnNodeId) {
        this(runId, userId, module, graphModule, threadId, kind, mode, profile,
                resumeOf, turnNodeId, "default", "", "", "");
    }

    public RunInsert {
        if (runId == null || runId.isEmpty()) {
            throw new IllegalArgumentException("runId 不能为空");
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
}
