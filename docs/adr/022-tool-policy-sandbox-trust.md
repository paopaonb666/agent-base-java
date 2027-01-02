# ADR-022：工具策略、持久化审批、沙箱与内容信任

- 状态：已采纳（W8）
- 日期：2026-12-31

## 决策

1. `ToolPolicyEngine` 按工具名/参数/角色输出 ALLOW/DENY/REQUIRE_APPROVAL；默认无规则全放行。
2. `ApprovalService` + `ApprovalStore`（内存参考实现，MySQL 表 0016）持久化审批请求与决定，支持 TTL 与按 run/tool 查询。
3. `SandboxProvider` SPI：`noop`（默认拒绝 EXEC）、`process`、`docker`；`python_repl` 仅沙箱可用时启用。
4. `ContentTrustPolicy` 默认 `mark` 外部工具结果，剥离角色控制标记；`ToolAbuseGuard` 限制调用频次与结果大小。
5. `AuditService` 哈希链审计，支持校验与 JSONL 导出。
