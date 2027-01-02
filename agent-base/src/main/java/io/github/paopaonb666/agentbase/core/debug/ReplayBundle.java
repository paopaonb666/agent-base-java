package io.github.paopaonb666.agentbase.core.debug;

import io.github.paopaonb666.agentbase.core.audit.AuditEvent;

import java.util.List;
import java.util.Map;

public record ReplayBundle(String runId, String tenantId, List<AuditEvent> auditEvents,
                           boolean recordedForkSupported, Object run, Object input,
                           List<?> events, List<?> usage,
                           List<Map<String, Object>> toolCalls, List<?> approvals,
                           Map<String, Object> diagnostics) {
}
