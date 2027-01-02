# ADR-020：成本预算从只记不拦升级为可配置拦截

- 状态：已采纳（W9 重启 ADR-019 的只记不拦决策）
- 日期：2026-12-31

## 背景

ADR-019 明确 W5 用量只记不拦；基座评估 12 项要求成本预算与超限拦截。

## 决策

1. 新增 `core/budget`：`BudgetService`、`BudgetGuard`、`CostCalculator`、`BudgetStore`。
2. `BUDGET_ENFORCEMENT=off|warn|enforce`，默认 `enforce`；无预算行=不限，配置预算后超限抛 `BudgetExceededException`，映射 `budget_exceeded`（429）。
3. 模型调用前预占（按输入估算+输出预留），成功后按实际 token 结算，失败释放；并发安全由 store 原子操作保证。
4. `LLM_PRICING_JSON` 配置每百万 token 输入/输出单价；默认保守价格可覆盖。
5. 保留 `off/warn` 兼容开关；`usage_records` 与预算账本对账。

## 后果

- 无预算配置的旧部署行为不变（不限）；配置预算后默认拦截。
- 预算并发与周期重置需要 MySQL/Redis 实现替换内存 store（接口已隔离）。
