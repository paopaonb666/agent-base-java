package io.github.paopaonb666.agentbase.core.run;

/**
 * 创建 run 的请求（W1；W4 {@code POST /v1/runs} 映射到本记录）。
 * {@code runId} 为空时生成 UUIDv7；{@code kind/mode/profile} 为空时取默认值。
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
        String turnNodeId) {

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
    }

    /** 常用构造：自动生成 runId、kind=INVOKE、mode=chat、profile=main。 */
    public static NewRunRequest of(String userId, String module, String graphModule,
                                   String threadId) {
        return new NewRunRequest(null, userId, module, graphModule, threadId,
                RunKind.INVOKE, "chat", "main", null);
    }
}
