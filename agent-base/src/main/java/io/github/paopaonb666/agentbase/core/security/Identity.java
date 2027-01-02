package io.github.paopaonb666.agentbase.core.security;

import java.util.LinkedHashSet;
import java.util.Set;

/** 已认证请求身份：租户、用户、角色与权限作用域的统一载体。 */
public record Identity(String tenantId, String userId, Set<String> roles,
                       Set<String> scopes, String authMode) {

    public Identity {
        tenantId = tenantId == null || tenantId.isBlank() ? "default" : tenantId;
        userId = userId == null || userId.isBlank() ? "default" : userId;
        roles = roles == null ? Set.of() : Set.copyOf(new LinkedHashSet<>(roles));
        scopes = scopes == null ? Set.of() : Set.copyOf(new LinkedHashSet<>(scopes));
        authMode = authMode == null || authMode.isBlank() ? "hmac" : authMode;
    }

    public static Identity defaultIdentity() {
        return new Identity("default", "default", Set.of("user"), Set.of(), "hmac");
    }

    public static Identity of(String tenantId, String userId, Set<String> roles) {
        return new Identity(tenantId, userId, roles, Set.of(), "hmac");
    }

    public boolean hasRole(String role) {
        return roles.contains(role);
    }
}
