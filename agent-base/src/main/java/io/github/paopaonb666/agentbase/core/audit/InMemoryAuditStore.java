package io.github.paopaonb666.agentbase.core.audit;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 内存审计 store（测试/单机）；MySQL 实现按同语义替换。 */
public final class InMemoryAuditStore implements AuditStore {

    private final Map<String, List<AuditEvent>> byTenant = new LinkedHashMap<>();

    @Override
    public synchronized AuditEvent append(String tenantId, String actorUserId, String action,
                                          String resourceType, String resourceId, String payloadJson) {
        String tenant = tenantId == null || tenantId.isBlank() ? "default" : tenantId;
        List<AuditEvent> events = byTenant.computeIfAbsent(tenant, k -> new ArrayList<>());
        AuditEvent last = events.isEmpty() ? null : events.get(events.size() - 1);
        long seq = last == null ? 1 : last.seq() + 1;
        String prev = last == null ? "GENESIS" : last.hash();
        String payload = payloadJson == null ? "{}" : payloadJson;
        String id = "aud_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        Instant now = Instant.now();
        String hash = hash(prev, tenant, seq, actorUserId, action, resourceType, resourceId, payload);
        AuditEvent event = new AuditEvent(id, tenant, seq,
                actorUserId == null ? "system" : actorUserId, action, resourceType,
                resourceId == null ? "" : resourceId, payload, prev, hash, now);
        events.add(event);
        return event;
    }

    @Override
    public synchronized List<AuditEvent> list(String tenantId, int limit) {
        List<AuditEvent> all = listAll(tenantId);
        int from = Math.max(0, all.size() - Math.max(1, limit));
        return List.copyOf(all.subList(from, all.size()));
    }

    @Override
    public synchronized List<AuditEvent> listAll(String tenantId) {
        return List.copyOf(byTenant.getOrDefault(tenantId == null ? "default" : tenantId, List.of()));
    }

    @Override
    public synchronized long nextSeq(String tenantId) {
        List<AuditEvent> events = byTenant.get(tenantId == null ? "default" : tenantId);
        return events == null || events.isEmpty() ? 1 : events.get(events.size() - 1).seq() + 1;
    }

    @Override
    public synchronized AuditEvent last(String tenantId) {
        List<AuditEvent> events = byTenant.get(tenantId == null ? "default" : tenantId);
        return events == null || events.isEmpty() ? null : events.get(events.size() - 1);
    }

    static String hash(String prev, String tenant, long seq, String actor, String action,
                       String resourceType, String resourceId, String payload) {
        String raw = String.join("|", prev, tenant, String.valueOf(seq),
                actor == null ? "" : actor, action == null ? "" : action,
                resourceType == null ? "" : resourceType, resourceId == null ? "" : resourceId,
                payload == null ? "" : payload);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
