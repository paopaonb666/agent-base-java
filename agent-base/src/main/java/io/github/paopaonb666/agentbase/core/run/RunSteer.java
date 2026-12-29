package io.github.paopaonb666.agentbase.core.run;

import java.time.Instant;

/** run_steers 行（v2 §5.4：只在节点边界消费，持久可重连）。 */
public record RunSteer(long id, String runId, String userId, String kind, String content,
                       Instant consumedAt, Instant createdAt) {

    public static final String KIND_USER = "user";
    public static final String KIND_SYSTEM = "system";

    public boolean consumed() {
        return consumedAt != null;
    }
}
