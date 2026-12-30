# 0.6.0 主干一期计划（2026-12-29）

本目录存放 agent-base-java 0.6.0「主干一期」的长期计划文档与阶段记录。

## 权威文本与基线

- [`v3-plan.md`](v3-plan.md)：设计权威《agent-base 主干改造方案 v3（第二轮质询整改版）》存档（正文原样，仅加首行存档说明）。
- [`baseline.md`](baseline.md)：W0 实测基线（测试数、JaCoCo、路由/事件/env 键/迁移清单）与复现命令；之后各阶段只追加「Wx 后」节。
- [`spikes/release-central.md`](spikes/release-central.md)：W0 发布前置 spike（Central Portal 元数据/签名/发布 gate 设计，不执行真实发布）。

## 阶段任务与产出（W0–W6）

| 阶段 | 主题 | 状态 | 产出/入口 |
|---|---|---|---|
| W0 | 基线治理、契约门禁先行、CI 三容器、发布前置 spike | 本单实现 | `contracts/`、`scripts/contracts/`、`.github/workflows/ci.yml`、`docs/freeze-policy.md`、`docs/reference-differences.md`、`docs/releasing.md`、`EnvKeyCatalog` 骨架 |
| W1 | Run 存储内核（迁移 0013/0014、RunStore/RunService/RunDispatch、状态机、配额门、线程删除墓碑） | 本单实现 | 结束后冻结 RunStore/RunService/RunDispatch 接口 |
| W2 | 执行内核与提交器（RunCursor、RunCommitter/TxRunner、RunEventCollector、RunExecutor/心跳/LeaseGuard、UsageLedger、Finalizer） | 本单实现 | `core/run/*`（W2 新引擎） |
| W3 | 队列、投递与维护（RunOutboxRelay、RunQueueConsumer/RunWorkerMain、RunMaintenance、SIGTERM drain、health/metrics） | 本单实现 | `core/run/RunOutboxRelay`/`RunMaintenance`、`extensions/runqueue/*`、`entrypoints/worker/RunWorkerMain` |
| W4 | `/v1/runs*` 协议面与 live 桥（RunsRoutes、RunEventStream、RunLiveBridge、旧路由委托、OpenAPI/SSE 契约） | 本单实现 | `entrypoints/server/RunsRoutes`、`RunEventStream`、`RunLiveBridge`、`RunInlineDispatcher`、`contracts/openapi.yaml` 严格 schema + `OpenApiStrictLintTest` + 6 连变异 |
| W5 | 计量与配置单源（LlmCallObserver、UsageRecorder、`/v1/usage`、EnvKeyCatalog 单源与逐键 sampleValue 门禁） | 本单实现 | `core/llm/LlmCallObserver`/`UsageRecorder`、`core/config/EnvKeyCatalog`（sampleValue/consumedBySettings）、`EnvKeyCatalogParameterizedTest` |
| W6 | 版本、发布与文档收口（Central、staging gate、OSV/CycloneDX、PIT、JaCoCo 0.80 + 新类 includes） | 本单实现 | `Version.java`/`VersionInfoIT`、`pom.xml` release/SBOM/PIT、`scripts/release/*`、`scripts/e2e/*`、`docs/releasing.md`、ADR-018/019 |

## 阶段文档约定

- 设计权威为 `v3-plan.md`；任务书与仓库现实冲突时停下报告，不自行改设计。
- 每阶段合入后在本目录追加对应阶段记录，并在 `baseline.md` 追加「Wx 后」实测数字、在 `CHANGELOG.md` 累积 `[0.6.0]` 未发布条目。
- 契约文件（`contracts/`）变更必须与实现、测试同 PR，并通过 CI `contracts` job。
