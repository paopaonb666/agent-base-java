package io.github.paopaonb666.agentbase.core.audit;

import java.util.List;

public interface AuditStore {

    AuditEvent append(String tenantId, String actorUserId, String action,
                      String resourceType, String resourceId, String payloadJson);

    List<AuditEvent> list(String tenantId, int limit);

    List<AuditEvent> listAll(String tenantId);

    long nextSeq(String tenantId);

    AuditEvent last(String tenantId);
}
