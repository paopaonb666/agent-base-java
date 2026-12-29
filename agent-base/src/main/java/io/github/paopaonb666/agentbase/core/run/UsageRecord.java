package io.github.paopaonb666.agentbase.core.run;

import java.time.Instant;

/** {@code usage_records} 的只读行（W2/W4 查询用）。 */
public record UsageRecord(
        long id,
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
        int attempt,
        Instant createdAt) {
}
