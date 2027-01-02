package io.github.paopaonb666.agentbase.entrypoints.server;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.security.Identity;
import io.github.paopaonb666.agentbase.core.security.TenantContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Collections;
import java.util.Enumeration;

/**
 * 身份/租户统一入口：API Key 模式解析 Bearer/X-API-Key 并把 key 透传给
 * 路由鉴权层；HMAC 模式只设置默认租户上下文（HMAC 由路由层单次校验，
 * 避免 nonce 重放缓存被二次消费）。
 */
public final class IdentityFilter extends OncePerRequestFilter {

    public static final String IDENTITY_ATTR = "agentbase.identity";

    private final Settings settings;
    private final AuthBackends.AuthBackend auth;

    public IdentityFilter(Settings settings, AuthBackends.AuthBackend auth) {
        this.settings = settings;
        this.auth = auth;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        try {
            String mode = settings.governance.authMode == null ? "hmac" : settings.governance.authMode.trim();
            Identity identity;
            HttpServletRequest next = request;
            if ("api_key".equalsIgnoreCase(mode) || "api-key".equalsIgnoreCase(mode)
                    || "jwt".equalsIgnoreCase(mode)) {
                String key = extractKey(request);
                identity = auth.resolve(null, key, null, null, settings);
                request.setAttribute(IDENTITY_ATTR, identity);
                next = new ApiKeyRequestWrapper(request, key);
            } else {
                String userId = request.getHeader("X-User-Id");
                String tenant = settings.governance.tenantDefault == null || settings.governance.tenantDefault.isBlank()
                        ? "default" : settings.governance.tenantDefault;
                String tenantHeader = request.getHeader("X-Tenant-Id");
                if (tenantHeader != null && tenantHeader.matches("[A-Za-z0-9_-]{1,64}")) {
                    tenant = tenantHeader;
                }
                identity = new Identity(tenant,
                        userId == null || userId.isBlank() ? "default" : userId,
                        Collections.singleton("user"), Collections.emptySet(), "hmac");
                request.setAttribute(IDENTITY_ATTR, identity);
            }
            TenantContext.set(identity);
            chain.doFilter(next, response);
        } finally {
            TenantContext.clear();
        }
    }

    private static String extractKey(HttpServletRequest request) {
        String authz = request.getHeader("Authorization");
        if (authz != null && authz.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return authz.substring(7).trim();
        }
        String key = request.getHeader("X-API-Key");
        return key == null ? "" : key.trim();
    }

    private static final class ApiKeyRequestWrapper extends HttpServletRequestWrapper {
        private final String key;

        ApiKeyRequestWrapper(HttpServletRequest request, String key) {
            super(request);
            this.key = key == null ? "" : key;
        }

        @Override
        public String getHeader(String name) {
            if ("X-User-Sig".equalsIgnoreCase(name)) {
                return key;
            }
            if ("X-User-Id".equalsIgnoreCase(name)) {
                return null;
            }
            return super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            if ("X-User-Sig".equalsIgnoreCase(name)) {
                return Collections.enumeration(Collections.singletonList(key));
            }
            if ("X-User-Id".equalsIgnoreCase(name)) {
                return Collections.emptyEnumeration();
            }
            return super.getHeaders(name);
        }
    }
}
