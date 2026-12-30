# contracts/ —— 规范源对外契约（唯一权威）

本目录是 `agent-base` 对外契约的唯一权威（Python 仓已冻结为对照实现，见 `docs/freeze-policy.md`）。
**契约变更必须与实现、测试同一 PR 更新本目录**，并由 CI `contracts` job 校验。

## 三件套

| 文件 | 内容 | 校验测试 |
|---|---|---|
| `openapi.yaml` | HTTP 路径/方法/参数名/响应码/流式标注（`x-produces`）；W4 补齐 `/v1/runs*`、`/v1/usage` 核心资源严格 schema（`components.schemas`：Run/RunList/RunEvent/Usage 等） | `ContractsOpenApiCoverageTest`（agent-base，Spring `RequestMappingHandlerMapping` 反射双向覆盖）+ `OpenApiStrictLintTest`（核心资源递归 lint：任意嵌套 required 列全 + `additionalProperties: false` + 禁组合子）+ `agent-base-memory` 的全量覆盖测试（含 `/v1/memory*`） |
| `events.schema.json` | SSE 封闭事件集（W0：8 类型；W4：新增 `run` 事件、`done`/`error` 可选 `run_id`、`error.code` 增 `run_conflict`）严格 JSON Schema（draft 2020-12） | `EventsSchemaTest`（逐类型/枚举校验 `Events.dataJson` 真实序列化结果） |
| `env.contract.json` | 从 `.env.example` 提取的 225 个有效键（W1 +5 `RUN_*`；W2 +`RUN_HEARTBEAT_SECONDS`；W3 +15 队列/worker/维护；W4 +5 live/SSE/裁剪；W5 +5 `USAGE_*`）（分节 + default + note + sampleValue + consumedBySettings） | `EnvContractTest`（`.env.example` ↔ 本文件 ↔ `EnvKeyCatalog` 三向相等）+ `EnvKeyCatalogParameterizedTest`（逐键 sampleValue 驱动 Settings 断言） |

`events.md` 说明 SSE 帧格式、事件清单、跨视图切换与 `after_seq` 规则；`EnvKeyCatalog` 位于
`agent-base/src/main/java/io/github/paopaonb666/agentbase/core/config/EnvKeyCatalog.java`（W5 将改为由它驱动 `Settings` 装载）。

## 怎么改契约

1. 改实现/测试的同时更新对应契约文件；不得只改契约不改实现（覆盖测试会红）。
2. 新增 env 键：先改 `.env.example`，再运行生成脚本同步契约与 catalog。
3. 核心资源 schema 必须严格（所有属性列入 `required` + `additionalProperties: false`），禁止用 `oneOf/anyOf/allOf` 包裹绕过。
4. 破坏性变更写进 `CHANGELOG.md` 迁移说明；评审重点核对 `contracts/` diff。

## 命令

```bash
# env 契约与 EnvKeyCatalog 生成 / 只校验（仅 Python 3 标准库）
python scripts/contracts/gen_env_catalog.py
python scripts/contracts/gen_env_catalog.py --check

# 契约测试（纯 Maven，不依赖 Python）
mvn -B -pl agent-base -am -Dtest='ContractsOpenApiCoverageTest,OpenApiStrictLintTest,EventsSchemaTest,EnvContractTest' -Dsurefire.failIfNoSpecifiedTests=false -Djacoco.skip=true test

# 6 连变异验证（逐项必须预期红；纯 Python 3 标准库，需 JDK 21 + Maven）
python scripts/contracts/contract_mutation_check.py
python scripts/contracts/contract_mutation_check.py --case openapi-core-schema-unstrict
```

## W5 扩展（本单 W4 不包含）
- W5：`EnvKeyCatalog` 升级为单源（解析器/sampleValue/requiredWhen），驱动 `Settings.load` 与逐键参数化测试。
