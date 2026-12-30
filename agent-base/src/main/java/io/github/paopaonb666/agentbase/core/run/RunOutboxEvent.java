package io.github.paopaonb666.agentbase.core.run;

import java.time.Instant;

/** outbox_events 行（W1 含 v3 调度列；W3 relay 消费）。 */
public record RunOutboxEvent(String eventId, String eventType, String payloadJson, String status,
                             int attempts, Instant createdAt, Instant availableAt,
                             Instant publishedAt, String claimedBy, Instant claimedAt) {
}
