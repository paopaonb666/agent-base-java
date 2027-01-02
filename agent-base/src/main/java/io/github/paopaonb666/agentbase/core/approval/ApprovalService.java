package io.github.paopaonb666.agentbase.core.approval;

import io.github.paopaonb666.agentbase.core.security.Identity;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 持久化审批服务：请求、决定、过期与查询；内存 store 可替换为 MySQL。 */
public final class ApprovalService {

    private final ApprovalStore store;
    private final Duration ttl;

    public ApprovalService() {
        this(new InMemoryApprovalStore(), Duration.ofMinutes(10));
    }

    public ApprovalService(ApprovalStore store, Duration ttl) {
        this.store = store == null ? new InMemoryApprovalStore() : store;
        this.ttl = ttl == null || ttl.isNegative() || ttl.isZero() ? Duration.ofMinutes(10) : ttl;
    }

    public ApprovalRequest request(Identity identity, String threadId, String runId,
                                   String callId, String toolName, String argsJson) {
        Instant now = Instant.now();
        ApprovalRequest req = new ApprovalRequest(
                "apr_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20),
                identity.tenantId(), identity.userId(), threadId, runId, callId, toolName,
                sha256(argsJson == null ? "" : argsJson),
                argsJson == null ? "" : argsJson.substring(0, Math.min(argsJson.length(), 500)),
                ApprovalStatus.PENDING, now.plus(ttl), null, null, now);
        return store.save(req);
    }

    public ApprovalRequest decide(String approvalId, Identity actor, ApprovalStatus decision, String comment) {
        if (decision != ApprovalStatus.APPROVED && decision != ApprovalStatus.REJECTED) {
            throw new IllegalArgumentException("decision 必须是 APPROVED|REJECTED");
        }
        ApprovalRequest req = store.find(approvalId)
                .orElseThrow(() -> new IllegalArgumentException("审批不存在: " + approvalId));
        if (actor == null || !req.tenantId().equals(actor.tenantId())) {
            throw new SecurityException("无权审批该请求：租户不匹配");
        }
        boolean privileged = actor.hasRole("admin") || actor.hasRole("operator");
        if (!req.userId().equals(actor.userId()) && !privileged) {
            throw new SecurityException("无权审批该请求：仅属主或同租户管理员可决定");
        }
        if (req.status() != ApprovalStatus.PENDING) {
            throw new IllegalStateException("审批已结束: " + req.status());
        }
        if (req.expired(Instant.now())) {
            return store.save(req.withStatus(ApprovalStatus.EXPIRED));
        }
        return store.save(req.decide(decision, actor.userId(), Instant.now()));
    }

    public Optional<ApprovalRequest> findApproved(String runId, String callId) {
        return store.findByRunCall(runId, callId)
                .filter(r -> r.status() == ApprovalStatus.APPROVED && !r.expired(Instant.now()));
    }

    public Optional<ApprovalRequest> findByRunCall(String runId, String callId) {
        return store.findByRunCall(runId, callId);
    }

    /** 按 run + 工具名查找已批准且未过期的审批（策略要求审批时使用）。 */
    public Optional<ApprovalRequest> findApprovedByTool(String runId, String toolName) {
        Instant now = Instant.now();
        return store.listByRun(runId).stream()
                .filter(r -> r.toolName().equals(toolName)
                        && r.status() == ApprovalStatus.APPROVED && !r.expired(now))
                .findFirst();
    }

    public List<ApprovalRequest> listByRun(String runId) {
        return store.listByRun(runId);
    }

    public List<ApprovalRequest> expirePending() {
        Instant now = Instant.now();
        for (ApprovalRequest r : store.listPending()) {
            if (r.expired(now)) {
                store.save(r.withStatus(ApprovalStatus.EXPIRED));
            }
        }
        return store.listPending();
    }

    private static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
