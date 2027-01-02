package io.github.paopaonb666.agentbase.core.security;

/** 基座权限点；角色到权限的映射可由 AUTH_ROLE_PERMISSIONS_JSON 覆写。 */
public enum Permission {
    RUN_CREATE,
    RUN_READ,
    RUN_CANCEL,
    MEMORY_READ,
    MEMORY_WRITE,
    MEMORY_ADMIN,
    TOOL_APPROVE,
    AUDIT_READ,
    BUDGET_ADMIN,
    TENANT_ADMIN
}
