package io.github.paopaonb666.agentbase.core.run;

import java.time.Instant;

/** run_events 行（W1 冻结存储模型；W2 提交器写入、W4 回放读取）。 */
public record RunEventRecord(String runId, long seq, int attempt, String eventType,
                             String eventJson, Instant createdAt) {
}
