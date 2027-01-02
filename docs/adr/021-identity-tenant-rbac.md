# ADR-021：身份、租户与角色权限模型

- 状态：已采纳（W7）
- 日期：2026-12-31

## 决策

1. 新增 `core/security`：`Identity(tenantId,userId,roles,scopes,authMode)`、`TenantContext`、`Permission`、`AuthorizationService`。
2. `AuthBackend` 增加 `resolve(...)` 默认方法；保留 HMAC，新增 API Key 认证（`AUTH_MODE=api_key` + `AUTH_API_KEYS` JSON）。
3. 默认租户 `default` 兼容旧部署；新端点按 `Permission` 判定，越权 403。
4. `PiiRedactor` 提供日志/审计脱敏；保留期与删除接口按租户/用户边界执行。
5. 未内置 JWT/JWKS，作为 `AuthBackend` SPI 扩展点（避免引入额外依赖）。
