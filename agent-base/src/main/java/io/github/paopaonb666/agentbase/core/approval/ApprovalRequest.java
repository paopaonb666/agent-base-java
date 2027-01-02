package io.github.paopaonb666.agentbase.core.approval;

import java.time.Instant;

/** 持久化审批请求；同一 run+call 唯一。 */
public record ApprovalRequest(String id, String tenantId, String userId, String threadId,
                              String runId, String callId, String toolName, String argsHash,
                              String argsPreview, ApprovalStatus status, Instant expiresAt,
                              String decidedBy, Instant decidedAt, Instant createdAt) {

    public ApprovalRequest withStatus(ApprovalStatus value) {
        return new ApprovalRequest(id, tenantId, userId, threadId, runId, callId, toolName,
                argsHash, argsPreview, value, expiresAt, decidedBy, decidedAt, createdAt);
    }

    public ApprovalRequest decide(ApprovalStatus value, String actor, Instant now) {
        return new ApprovalRequest(id, tenantId, userId, threadId, runId, callId, toolName,
                argsHash, argsPreview, value, expiresAt, actor, now, createdAt);
    }

    public boolean expired(Instant now) {
        return expiresAt != null && !now.isBefore(expiresAt);
    }
}
