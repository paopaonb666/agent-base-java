package io.github.paopaonb666.agentbase.core.privacy;

import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.audit.AuditEvent;
import io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime;
import io.github.paopaonb666.agentbase.core.security.Identity;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 数据主体隐私导出与擦除（GDPR 风格），按身份 userId 收口，审计留痕。 */
public final class DataRetentionService {

    private final AgentRuntime runtime;

    public DataRetentionService(AgentRuntime runtime) {
        this.runtime = runtime;
    }

    public Map<String, Object> export(Identity identity) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenant_id", identity.tenantId());
        out.put("user_id", identity.userId());
        out.put("exported_at", Instant.now().toString());
        var memory = runtime.memory();
        Map<String, Object> data = memory == null ? Map.of() : memory.exportUserData(identity.userId());
        out.put("memories", data.getOrDefault("memories", List.of()));
        out.put("blocks", data.getOrDefault("blocks", List.of()));
        out.put("ops", data.getOrDefault("ops", List.of()));
        out.put("counts", data.getOrDefault("counts", Map.of("memories", 0, "blocks", 0, "ops", 0)));
        List<AuditEvent> events = GovernanceRuntime.current().audit()
                .list(identity.tenantId(), 1000).stream()
                .filter(e -> identity.userId().equals(e.actorUserId()))
                .toList();
        out.put("audit_events", events);
        return out;
    }

    public Map<String, Object> erase(Identity identity) {
        var memory = runtime.memory();
        Map<String, Object> erased = memory == null ? Map.of("deleted", 0) : memory.eraseUserData(identity.userId());
        Object deleted = erased.getOrDefault("deleted", 0);
        GovernanceRuntime.current().audit().record(identity.tenantId(), identity.userId(),
                "privacy.erase", "user", identity.userId(),
                "{\"deleted\":" + deleted + "}");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenant_id", identity.tenantId());
        out.put("user_id", identity.userId());
        out.put("deleted", deleted);
        out.put("erased_at", Instant.now().toString());
        return out;
    }
}
