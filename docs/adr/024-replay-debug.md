# ADR-024：调试重放与 recorded fork

- 状态：已采纳（W14）；第 2 条 **Superseded by ADR-026**
- 日期：2026-12-31
- 关系：ADR-026 取代第 2 条“recorded fork 仅元数据、不产生真实副作用”的约束（recorded fork 现创建真实可执行 run）

## 决策

1. `ReplayService` 按 tenant + runId 汇总审计事件，提供只读 `ReplayBundle`。
2. `forkRecorded` 生成 recorded fork 元数据并写审计，声明不产生真实副作用；live fork 仍走正常策略/审批/预算。
3. HTTP 端点 `GET /v1/runs/{run_id}/replay` 受 `RUN_READ` 权限保护。
4. 事件回放 SSE 与前端 Replay 面板作为后续 UI 扩展，当前先保证服务端 bundle 可用。
