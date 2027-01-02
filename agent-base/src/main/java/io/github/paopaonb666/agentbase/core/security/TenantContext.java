package io.github.paopaonb666.agentbase.core.security;

import org.slf4j.MDC;

/** 当前请求/执行上下文的身份与租户；MDC 透传到工具/模型线程。 */
public final class TenantContext {

    private static final String TENANT_KEY = "tenant_id";
    private static final String USER_KEY = "user_id";
    private static final ThreadLocal<Identity> CURRENT = new ThreadLocal<>();

    private TenantContext() {}

    public static void set(Identity identity) {
        Identity value = identity == null ? Identity.defaultIdentity() : identity;
        CURRENT.set(value);
        MDC.put(TENANT_KEY, value.tenantId());
        MDC.put(USER_KEY, value.userId());
    }

    public static Identity current() {
        Identity value = CURRENT.get();
        return value == null ? Identity.defaultIdentity() : value;
    }

    public static String currentTenantId() {
        return current().tenantId();
    }

    public static String currentUserId() {
        return current().userId();
    }

    public static void clear() {
        CURRENT.remove();
        MDC.remove(TENANT_KEY);
        MDC.remove(USER_KEY);
    }
}
