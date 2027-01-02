package io.github.paopaonb666.agentbase.core.security;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 角色/权限判定单源；默认内置角色，JSON 可覆写。 */
public final class AuthorizationService {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Map<String, Set<Permission>> DEFAULTS = defaults();
    private final Map<String, Set<Permission>> rolePermissions;

    public AuthorizationService() {
        this(DEFAULTS);
    }

    public AuthorizationService(Map<String, Set<Permission>> rolePermissions) {
        this.rolePermissions = Map.copyOf(rolePermissions);
    }

    public static AuthorizationService fromJson(String json) {
        if (json == null || json.isBlank()) {
            return new AuthorizationService();
        }
        try {
            Map<String, List<String>> raw = MAPPER.readValue(json,
                    new TypeReference<Map<String, List<String>>>() {});
            if (raw.isEmpty()) {
                return new AuthorizationService();
            }
            Map<String, Set<Permission>> out = new LinkedHashMap<>();
            for (Map.Entry<String, List<String>> e : raw.entrySet()) {
                Set<Permission> perms = EnumSet.noneOf(Permission.class);
                for (String p : e.getValue()) {
                    perms.add(Permission.valueOf(p.trim().toUpperCase()));
                }
                out.put(e.getKey(), perms);
            }
            return new AuthorizationService(out);
        } catch (Exception e) {
            throw new IllegalArgumentException("AUTH_ROLE_PERMISSIONS_JSON 非法: " + e.getMessage(), e);
        }
    }

    private static Map<String, Set<Permission>> defaults() {
        Map<String, Set<Permission>> m = new LinkedHashMap<>();
        m.put("viewer", EnumSet.of(Permission.RUN_READ, Permission.MEMORY_READ));
        m.put("user", EnumSet.of(Permission.RUN_CREATE, Permission.RUN_READ, Permission.RUN_CANCEL,
                Permission.MEMORY_READ, Permission.MEMORY_WRITE, Permission.TOOL_APPROVE));
        m.put("operator", EnumSet.allOf(Permission.class));
        m.put("admin", EnumSet.allOf(Permission.class));
        m.put("service", EnumSet.of(Permission.RUN_CREATE, Permission.RUN_READ, Permission.RUN_CANCEL,
                Permission.MEMORY_READ, Permission.MEMORY_WRITE, Permission.TOOL_APPROVE));
        return m;
    }

    public boolean allowed(Identity identity, Permission permission) {
        if (identity == null) {
            return false;
        }
        for (String role : identity.roles()) {
            if (rolePermissions.getOrDefault(role, Set.of()).contains(permission)) {
                return true;
            }
        }
        return identity.scopes().contains(permission.name());
    }

    public void require(Identity identity, Permission permission) {
        if (!allowed(identity, permission)) {
            throw new SecurityException("缺少权限: " + permission);
        }
    }

    public Set<String> roles() {
        return rolePermissions.keySet();
    }

    public static Set<Permission> parsePermissions(String csv) {
        Set<Permission> out = new LinkedHashSet<>();
        if (csv == null || csv.isBlank()) {
            return out;
        }
        for (String part : csv.split(",")) {
            out.add(Permission.valueOf(part.trim().toUpperCase()));
        }
        return out;
    }
}
