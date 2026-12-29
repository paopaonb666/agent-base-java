package io.github.paopaonb666.agentbase.core.run;

/**
 * 一条待写入 {@code usage_records} 的计量记录（W2/W5）：run 来源在 finish
 * 事务内原子落库；非 run 来源由 UsageRecorder 批量刷盘。
 */
public record UsageRecordDraft(
        String runId,
        String userId,
        String module,
        String threadId,
        String source,
        String profile,
        String model,
        int promptTokens,
        int completionTokens,
        int totalTokens,
        int durationMs,
        boolean ok,
        int fallbackIndex,
        String errorKind,
        int attempt) {

    public UsageRecordDraft {
        source = source == null || source.isEmpty() ? "run" : source;
        profile = profile == null || profile.isEmpty() ? "main" : profile;
        model = model == null ? "" : model;
        promptTokens = Math.max(0, promptTokens);
        completionTokens = Math.max(0, completionTokens);
        totalTokens = Math.max(totalTokens, promptTokens + completionTokens);
        durationMs = Math.max(0, durationMs);
        fallbackIndex = Math.max(0, fallbackIndex);
        attempt = Math.max(0, attempt);
    }

    /** 便捷构造：run 来源（attempt 由 finish 事务按当前 run.attempt 归属）。 */
    public static UsageRecordDraft run(String runId, String userId, String module, String threadId,
                                       String profile, String model, int promptTokens,
                                       int completionTokens, int durationMs, boolean ok,
                                       int fallbackIndex, String errorKind) {
        return new UsageRecordDraft(runId, userId, module, threadId, "run", profile, model,
                promptTokens, completionTokens, promptTokens + completionTokens, durationMs,
                ok, fallbackIndex, errorKind, 0);
    }
}
