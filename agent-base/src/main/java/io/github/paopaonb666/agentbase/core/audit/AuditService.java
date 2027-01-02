package io.github.paopaonb666.agentbase.core.audit;

import java.util.ArrayList;
import java.util.List;

/** 审计门面：写入、哈希链校验、JSONL 导出。 */
public final class AuditService {

    private final AuditStore store;
    private final io.github.paopaonb666.agentbase.core.security.PiiRedactor redactor;

    public AuditService() {
        this(new InMemoryAuditStore());
    }

    public AuditService(AuditStore store) {
        this(store, new io.github.paopaonb666.agentbase.core.security.PiiRedactor());
    }

    public AuditService(AuditStore store, io.github.paopaonb666.agentbase.core.security.PiiRedactor redactor) {
        this.store = store == null ? new InMemoryAuditStore() : store;
        this.redactor = redactor == null ? new io.github.paopaonb666.agentbase.core.security.PiiRedactor() : redactor;
    }

    public AuditEvent record(String tenantId, String actorUserId, String action,
                             String resourceType, String resourceId, String payloadJson) {
        String redacted = payloadJson == null ? null : redactor.redactJson(payloadJson);
        return store.append(tenantId, actorUserId, action, resourceType, resourceId, redacted);
    }

    public List<AuditEvent> list(String tenantId, int limit) {
        return store.list(tenantId, limit);
    }

    public boolean verify(String tenantId) {
        List<AuditEvent> events = store.listAll(tenantId);
        String prev = "GENESIS";
        long seq = 1;
        for (AuditEvent e : events) {
            if (e.seq() != seq || !e.prevHash().equals(prev)) {
                return false;
            }
            String expected = InMemoryAuditStore.hash(e.prevHash(), e.tenantId(), e.seq(),
                    e.actorUserId(), e.action(), e.resourceType(), e.resourceId(), e.payloadJson());
            if (!expected.equals(e.hash())) {
                return false;
            }
            prev = e.hash();
            seq++;
        }
        return true;
    }

    public String exportJsonl(String tenantId) {
        StringBuilder sb = new StringBuilder();
        for (AuditEvent e : store.listAll(tenantId)) {
            sb.append("{\"id\":\"").append(e.id())
                    .append("\",\"tenant_id\":\"").append(e.tenantId())
                    .append("\",\"seq\":").append(e.seq())
                    .append(",\"actor\":\"").append(e.actorUserId())
                    .append("\",\"action\":\"").append(e.action())
                    .append("\",\"resource_type\":\"").append(e.resourceType())
                    .append("\",\"resource_id\":\"").append(e.resourceId())
                    .append("\",\"prev_hash\":\"").append(e.prevHash())
                    .append("\",\"hash\":\"").append(e.hash())
                    .append("\",\"created_at\":\"").append(e.createdAt()).append("\"}\n");
        }
        return sb.toString();
    }

    public List<AuditEvent> listAll(String tenantId) {
        return new ArrayList<>(store.listAll(tenantId));
    }
}
