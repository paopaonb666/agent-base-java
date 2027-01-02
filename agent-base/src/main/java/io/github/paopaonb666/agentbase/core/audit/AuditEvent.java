package io.github.paopaonb666.agentbase.core.audit;

import java.time.Instant;

/** 追加式审计事件；同租户内 seq 递增、hash 串联 prev_hash。 */
public record AuditEvent(String id, String tenantId, long seq, String actorUserId,
                         String action, String resourceType, String resourceId,
                         String payloadJson, String prevHash, String hash, Instant createdAt) {
}
