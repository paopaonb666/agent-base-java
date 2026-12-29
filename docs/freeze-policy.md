# 规范源与 Python 冻结口径

> 生效日期：2026-12-29（0.6.0 主干一期 W0 起）。本文件定义 `agent-base-java` 与
> Python 仓 `paopaonb666/agent-base` 的职责边界与变更纪律。

## 1. 规范源规则

- 本仓库（`agent-base-java`）是 `agent-base` 的**规范源（canonical implementation）**。
- 新契约、新行为、新表、新配置键只允许在本仓库先落；Python 仓不再对齐新面，只作历史对照与行为参照。
- 对外行为以本仓库 `contracts/` 为唯一权威：HTTP 路由/方法/参数/状态码、SSE 事件、环境变量键。
- 内部实现差异登记在 [`docs/reference-differences.md`](reference-differences.md)。

## 2. Python 冻结口径

Python 仓 `paopaonb666/agent-base` 冻结为**对照实现**，只接受以下两类变更：

| 类别 | 判定标准 | 示例 |
|---|---|---|
| 安全修复 | 存在 CVE / 依赖漏洞 / 凭据泄露风险，且修复不改变对外契约 | 依赖版本安全升级、泄露凭据清理 |
| 阻断性缺陷 | 服务无法启动、数据损坏或核心流程完全不可用，且无法绕行 | 启动崩溃、数据写坏、鉴权失效 |

- 其他 PR（新功能、新契约对齐、重构、文案/性能优化等）一律不接受。
- 修复必须保持对照实现自身可运行，并在 PR 说明中引用对应 CVE/故障证据。

## 3. Python 仓 CI 口径

- 保留 `lint` / `mypy` / `pytest` / `pip-audit`，用于守护对照实现自身不腐化。
- **取消跨语言契约哨兵**：不再以「Python 对齐新契约」作为门禁；契约唯一权威是本仓库 `contracts/`。
- 本仓库 CI 的 `contracts` job 负责契约门禁（OpenAPI 路由反射覆盖、SSE Schema、env 契约、变异脚本）。

## 4. 变更流程

- 契约变更必须与实现、测试在**同一 PR** 更新 `contracts/`（`openapi.yaml`、`events.schema.json`、`env.contract.json` 及对应说明文档），并跑通 `contracts` job。
- 评审提醒：`contracts/` 变更需由维护者重点核对；CI 变红不得绕过或删断言。
- 破坏性变更必须写进 `CHANGELOG.md` 的迁移说明，并在相关 ADR / 部署文档中注明影响与回滚方式。
- 配置键变更同步更新 `.env.example`、`contracts/env.contract.json` 与 `EnvKeyCatalog`（同一 PR）。
