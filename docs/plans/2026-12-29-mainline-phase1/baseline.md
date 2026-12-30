# 0.6.0 主干一期基线实测（W0）

> 采集时间：2026-12-29（Asia/Shanghai）
> 基线：`main` @ `0918f3b`（0.5.0，干净工作树，W0 改动之前）
> 环境：Windows 11 x86_64，Git Bash（MINGW64_NT-10.0-26300）；JDK 21.0.3（Oracle，`C:\Program Files\Java\jdk-21`）；Maven 3.9.6（`C:\Program Files\Java\apache-maven-3.9.6`，Git Bash 下经 `mvn.cmd` 启动）；Python 3.12.6。
> 口径：Maven 命令均带 `-B`；本机 `mvn` shell 脚本因路径转换无法加载 classworlds，按仓库 README 约定使用 `mvn.cmd` 并显式设置 `JAVA_HOME` 为 JDK 21。

## 1. 构建与测试（实测）

| 项 | 命令 | 结果 | 耗时 |
|---|---|---|---|
| 打包（跳过测试） | `mvn -B -DskipTests package` | BUILD SUCCESS | 59.8 s（59.832 s） |
| 全量验证 | `mvn -B verify` | BUILD SUCCESS；JaCoCo 门通过 | 73 s（01:10 min） |

`mvn -B verify` 测试汇总（surefire）：

| 模块 | Tests run | Failures | Errors | Skipped |
|---|---|---|---|---|
| `agent-base` | 1090 | 0 | 0 | 0 |
| `agent-base-memory` | 246 | 0 | 0 | 0 |
| **合计** | **1336** | **0** | **0** | **0** |

- 测试文件实测：`agent-base` 133 个 `*Test.java`，`agent-base-memory` 33 个，合计 166（任务书背景写的 177 为估算值，以本实测为准）；`@Test` 注解计数 1336，与 surefire 合计一致。
- 主源码文件实测：`agent-base` + `agent-base-memory` 共 214 个 `.java`（任务书背景写的 191 为估算值，以本实测为准）。

JaCoCo 行/分支覆盖率（`agent-base/target/site/jacoco/jacoco.csv` 与 `agent-base-memory/target/site/jacoco/jacoco.csv`）：

| 模块 | LINE covered / total | LINE 覆盖率 | BRANCH covered / total | BRANCH 覆盖率 |
|---|---|---|---|---|
| `agent-base` | 12896 / 15436 | 0.8354（83.54%） | 6309 / 8684 | 0.7265（72.65%） |
| `agent-base-memory` | 3404 / 4140 | 0.8222（82.22%） | 1648 / 2273 | 0.7250（72.50%） |

- JaCoCo 门：`pom.xml` `check-coverage` BUNDLE LINE ≥ 0.78；两 bundle 均通过（`All coverage checks have been met.`）。

## 2. 对外接口面统计

### 2.1 HTTP 路由

口径：扫描 `io.github.paopaonb666.agentbase` 包下 `@RestController` 类中的映射注解（含全限定写法与无参 `@GetMapping`/`@PostMapping`；不统计 `@RestControllerAdvice` 与 Spring 内部 handler），按「类级 `@RequestMapping` 前缀 + 方法级路径」归一为完整路径；同一路径不同方法各计 1 条。

- 控制器类（6 个）与端点数：
  - `entrypoints/server/routes/AgentsRoutes.java`：11
  - `entrypoints/server/routes/FilesRoutes.java`：7
  - `entrypoints/server/routes/SystemRoutes.java`：6
  - `entrypoints/server/routes/TreeRoutes.java`：6
  - `entrypoints/server/routes/TriggersRoutes.java`：1
  - `agent-base-memory/.../memory/api/MemoryApiController.java`：13
- **合计：44 个端点**（`contracts/openapi.yaml` 逐条登记 44 条 operation）。

### 2.2 SSE 事件类型（8 个，封闭集）

以 `agent-base/src/main/java/io/github/paopaonb666/agentbase/extensions/events/Events.java` 的 `typeOf` 为唯一来源：

`ping`、`step`、`delta`、`tool_call`、`plan`、`sources`、`done`、`error`。

- W0 现状：SSE 帧只有 `event:` + `data:`，**无 `id:`**；`ping` 不入库；事件 JSON 由 `Events.dataJson`（Jackson，`JsonInclude.ALWAYS`）序列化。
- W4 计划新增 `run` 事件与 `id:`，本基线不包含。

### 2.3 环境变量契约

- `.env.example` 有效键（未注释的 `^[A-Z0-9_]+=` 行）实测 **194** 个（与任务书「约 194」一致）。
- 分节标题（`# ── ... ──`）实测 29 个；其中 Miner 节全部键为注释示例、无有效键，`env.contract.json` 收录 28 个非空分节；被注释的示例键（`# KEY=...`）34 个，**不计入**键集合（键集合口径 = 有效键）。
- 生成物：`contracts/env.contract.json`、`agent-base/.../core/config/EnvKeyCatalog.java`（均由 `scripts/contracts/gen_env_catalog.py` 从 `.env.example` 生成/校验）。

### 2.4 现有迁移（`CoreStoreDdl.MYSQL_MIGRATIONS`）

- `0011_drop_cost_usage` —— 移除遗留成本账本表（对齐 Python alembic 0011）
- `0012_middleware_tables` —— 新增 `outbox_events` 与 `task_idempotency`（对齐 Python alembic 0012）

记录表：`core_schema_versions`。

## 3. 复现命令

```bash
export JAVA_HOME='C:\Program Files\Java\jdk-21'
MVN='/c/Program Files/Java/apache-maven-3.9.6/bin/mvn.cmd'

# 打包（跳过测试）
"$MVN" -B -DskipTests package

# 全量测试 + JaCoCo 门
"$MVN" -B verify

# 覆盖率（csv 汇总）
python - <<'PY'
import csv, glob
for mod in ['agent-base', 'agent-base-memory']:
    rows = list(csv.DictReader(open(f'{mod}/target/site/jacoco/jacoco.csv', encoding='utf-8')))
    m = sum(int(r['LINE_MISSED']) for r in rows); c = sum(int(r['LINE_COVERED']) for r in rows)
    bm = sum(int(r['BRANCH_MISSED']) for r in rows); bc = sum(int(r['BRANCH_COVERED']) for r in rows)
    print(mod, c, c + m, round(c / (c + m), 4), bc, bc + bm, round(bc / (bc + bm), 4))
PY

# 键数
grep -cE '^[A-Z0-9_]+=' .env.example

# 迁移 id
grep -nE 'new SchemaMigrations\\.Migration' -A1 agent-base/src/main/java/io/github/paopaonb666/agentbase/core/storage/CoreStoreDdl.java

# SSE 事件类型
grep -nE 'instanceof .*Event' agent-base/src/main/java/io/github/paopaonb666/agentbase/extensions/events/Events.java
```

## 4. 后续记录规则

本文件只追加不覆盖；W1–W6 每单合入后追加「Wx 后」新节，记录当时实测的测试总数、覆盖率、端点/键/事件数变化与命令。

## W0 后

> 采集时间：2026-12-29；工作树含 W0 改动；本地运行环境同上（JDK 21.0.3 + Maven 3.9.6 `mvn.cmd`）。

| 项 | W0 前 | W0 后 | 变化 |
|---|---|---|---|
| `mvn -B verify` 耗时 | 73 s | 71–72 s（01:09–01:10 min） | 基本持平（带 CI 中间件 env 变量运行） |
| `agent-base` tests | 1090 | 1094 | +4（ContractsOpenApiCoverageTest 1 + EventsSchemaTest 2 + EnvContractTest 1） |
| `agent-base-memory` tests | 246 | 247 | +1（MemoryContractsOpenApiCoverageTest） |
| 合计 tests / skipped | 1336 / 0 | **1341 / 0** | +5 |
| JaCoCo LINE `agent-base` | 12896/15436 = 0.8354 | 12909/15448 = **0.8356** | 覆盖率门（0.78）通过 |
| JaCoCo BRANCH `agent-base` | 6309/8684 = 0.7265 | 6312/8686 = **0.7267** | — |
| JaCoCo LINE `agent-base-memory` | 3404/4140 = 0.8222 | 3406/4140 = **0.8227** | 覆盖率门（0.78）通过 |
| JaCoCo BRANCH `agent-base-memory` | 1648/2273 = 0.7250 | 1649/2273 = **0.7255** | — |
| HTTP 端点 | 44 | 44（`contracts/openapi.yaml` 39 path / 44 operation） | 未增删路由（契约门禁锁住） |
| `.env.example` 有效键 | 194 | 194（`contracts/env.contract.json` keyCount=194） | 未增删键（仅注释路径更新，见 W0 报告偏差） |
| SSE 事件类型 | 8 | 8（`contracts/events.schema.json`） | 未增删事件 |
| `CoreStoreDdl` 迁移 | 0011/0012 | 0011/0012 | 未改表/迁移 |
| 契约变异脚本 | — | 5 case 全 RED（72.5 s，本地） | `drop-openapi-path` / `add-unregistered-endpoint` / `event-type-flip` / `event-required-drop` / `env-add-key` |

W0 新增命令：

```bash
python scripts/contracts/gen_env_catalog.py --check
python scripts/contracts/contract_mutation_check.py            # 5 case 必须全 RED
mvn -B -pl agent-base -am -Dtest='ContractsOpenApiCoverageTest,EventsSchemaTest,EnvContractTest' \
  -Dsurefire.failIfNoSpecifiedTests=false test
mvn -B -s mvn-settings.xml -DskipTests help:effective-pom       # 验证 pom 元数据
```

## W1 后

> 采集时间：2026-12-29；工作树含 W1 改动（Run 存储内核）；本地 JDK 21.0.3 + Maven 3.9.6 `mvn.cmd`。
> 真 MySQL 8 集成测试：临时启动 MySQL 8.0.43（独立端口 3307，库 `agent_base_test`），以
> `CHECKPOINTER_MYSQL_*` + `REQUIRE_MYSQL_IT=true` 运行；`mvn -B verify` 含全部 15 个 MySQL 8 集成用例（0 skipped）。

| 项 | W0 后 | W1 后 | 变化 |
|---|---|---|---|
| `mvn -B verify` 耗时 | 71–72 s | 113 s（01:53 min，含 MySQL 8 集成测试） | +41 s |
| `agent-base` tests | 1094 | 1146 | +52（W1 新增/扩展用例） |
| `agent-base-memory` tests | 247 | 247 | 0 |
| 合计 tests / skipped | 1341 / 0 | **1393 / 0** | +52 |
| JaCoCo LINE `agent-base` | 12909/15448 = 0.8356 | 14213/16781 = **0.8470** | 覆盖率门（0.78）通过 |
| JaCoCo BRANCH `agent-base` | 6312/8686 = 0.7267 | 6764/9223 = **0.7334** | — |
| JaCoCo LINE `agent-base-memory` | 3406/4140 = 0.8227 | 3406/4140 = **0.8227** | 未改动 memory 模块 |
| JaCoCo BRANCH `agent-base-memory` | 1649/2273 = 0.7255 | 1649/2273 = **0.7255** | — |
| HTTP 端点 | 44 | 44 | 未增删路由 |
| `.env.example` 有效键 | 194 | **199**（+5 个 `RUN_*` 键） | `contracts/env.contract.json` 同步，`gen_env_catalog.py --check` OK |
| SSE 事件类型 | 8 | 8 | 未增删事件 |
| `CoreStoreDdl` 迁移 | 0011/0012 | **0011/0012/0013_run_engine/0014_usage_ledger** | 新增 0013/0014 |

W1 新增/扩展测试实测（surefire）：

- `RunStatusTest` 4、`RunDomainTest` 5、`RunServiceMemoryTest` 14、`RunStoresTest` 4、`SettingsRunTest` 4（合计 31 个纯内存/配置/装配用例）
- `MysqlSchemaIntegrationTest` 4、`MysqlRunStoreIntegrationTest` 11（合计 15 个真 MySQL 8 用例）
- 既有 `CoreStoreDdlTest` 6、`SchemaMigrationsTest` 8、`ThreadDataPurgerTest` 6（含 W1 扩展断言）

W1 新增命令：

```bash
# 真 MySQL 8 集成测试（以独立端口 3307 为例；CI java job 用 3306 服务容器）
CHECKPOINTER_MYSQL_HOST=127.0.0.1 CHECKPOINTER_MYSQL_PORT=3307 \
CHECKPOINTER_MYSQL_USER=root CHECKPOINTER_MYSQL_PASSWORD=agent_test_pw \
CHECKPOINTER_MYSQL_DATABASE=agent_base_test REQUIRE_MYSQL_IT=true \
mvn -B -pl agent-base -am -Dtest='MysqlSchemaIntegrationTest,MysqlRunStoreIntegrationTest' \
  -Dsurefire.failIfNoSpecifiedTests=false -Djacoco.skip=true test

# W1 全量验证（含 MySQL 8 集成测试 + JaCoCo 门）
CHECKPOINTER_MYSQL_HOST=127.0.0.1 CHECKPOINTER_MYSQL_PORT=3307 \
CHECKPOINTER_MYSQL_USER=root CHECKPOINTER_MYSQL_PASSWORD=agent_test_pw \
CHECKPOINTER_MYSQL_DATABASE=agent_base_test REQUIRE_MYSQL_IT=true \
mvn -B verify
```

W1 契约门禁复跑（本地）：`gen_env_catalog.py --check` OK（199 键）；契约测试 4 个全绿；5 连变异脚本 5/5 RED（`--tmp-dir D:/agent-base-plan/mut-tmp` 规避 Windows 8.3 短路径下 Maven `-pl` 识别问题；CI Linux 不受影响）。

## W2 后

> 采集时间：2026-12-30；工作树含 W2 改动（执行内核与提交器）；本地 JDK 21.0.3 + Maven 3.9.6 `mvn.cmd`。
> 真 MySQL 8 集成测试：临时启动 MySQL 8.0.43（独立端口 3307，库 `agent_base_test`），以
> `CHECKPOINTER_MYSQL_*` + `REQUIRE_MYSQL_IT=true` 运行；`mvn -B verify` 含全部 19 个 MySQL 8 集成用例（0 skipped）。

| 项 | W1 后 | W2 后 | 变化 |
|---|---|---|---|
| `mvn -B verify` 耗时 | 113 s | 98 s（01:38 min，含 MySQL 8 集成测试） | -15 s |
| `agent-base` tests | 1146 | 1176 | +30（W2 新增/扩展用例） |
| `agent-base-memory` tests | 247 | 247 | 0 |
| 合计 tests / skipped | 1393 / 0 | **1423 / 0** | +30 |
| JaCoCo LINE `agent-base` | 14213/16781 = 0.8470 | 14874/17608 = **0.8447** | 覆盖率门（0.78）通过 |
| JaCoCo BRANCH `agent-base` | 6764/9223 = 0.7334 | 6997/9603 = **0.7286** | — |
| JaCoCo LINE `agent-base-memory` | 3406/4140 = 0.8227 | 3406/4140 = **0.8227** | 未改动 memory 模块 |
| JaCoCo BRANCH `agent-base-memory` | 1649/2273 = 0.7255 | 1649/2273 = **0.7255** | — |
| `core.run` LINE / BRANCH | — | 1672/1891 = **0.8842** / 577/785 = **0.7350** | 新包基线（W6 门禁 ≥0.85 / ≥0.75 前观测值） |
| HTTP 端点 | 44 | 44 | 未增删路由 |
| `.env.example` 有效键 | 199 | **200**（+`RUN_HEARTBEAT_SECONDS`） | `contracts/env.contract.json` 同步，`gen_env_catalog.py --check` OK |
| SSE 事件类型 | 8 | 8 | 未增删事件 |
| `CoreStoreDdl` 迁移 | 0011–0014 | 0011–0014 | 未改表/迁移 |

W2 新增/扩展测试实测（surefire）：

- `RunCursorTest` 4、`RunEventCollectorTest` 4、`HeartbeatLoopTest` 4、`LeaseGuardTest` 2、`RunExecutorTest` 6、`RunFinalizerTest` 4、`CursorBypassTest` 2（合计 26 个纯内存/单测用例）
- `MysqlRunExecutorIntegrationTest` 4（真 MySQL 8：T0 多轮/审批恢复、T1/T15 接管与僵尸 fencing、T18 原子计量/Finalizer 幂等、T19 心跳分类）
- 修改既有 `CompiledGraphTest`：压缩钩子改为仅成功终态触发（v3 §2.3 需求变更）

W2 新增命令：

```bash
# 真 MySQL 8 集成测试（以独立端口 3307 为例；CI java job 用 3306 服务容器）
CHECKPOINTER_MYSQL_HOST=127.0.0.1 CHECKPOINTER_MYSQL_PORT=3307 \
CHECKPOINTER_MYSQL_USER=root CHECKPOINTER_MYSQL_PASSWORD=agent_test_pw \
CHECKPOINTER_MYSQL_DATABASE=agent_base_test REQUIRE_MYSQL_IT=true \
mvn -B -pl agent-base -am -Dtest='MysqlRunExecutorIntegrationTest' \
  -Dsurefire.failIfNoSpecifiedTests=false -Djacoco.skip=true test

# W2 全量验证（含 MySQL 8 集成测试 + JaCoCo 门）
CHECKPOINTER_MYSQL_HOST=127.0.0.1 CHECKPOINTER_MYSQL_PORT=3307 \
CHECKPOINTER_MYSQL_USER=root CHECKPOINTER_MYSQL_PASSWORD=agent_test_pw \
CHECKPOINTER_MYSQL_DATABASE=agent_base_test REQUIRE_MYSQL_IT=true \
mvn -B verify
```

## W3 后

> 采集时间：2026-12-30；工作树含 W3 改动（队列、投递与维护）；本地 JDK 21.0.3 + Maven 3.9.6 `mvn.cmd`。
> 真 MySQL 8 集成测试：临时启动 MySQL 8.0.43（独立端口 3307，库 `agent_base_test`），以
> `CHECKPOINTER_MYSQL_*` + `REQUIRE_MYSQL_IT=true` 运行；`mvn -B verify` 含全部 23 个 MySQL 8 集成用例（0 skipped）。

| 项 | W2 后 | W3 后 | 变化 |
|---|---|---|---|
| `mvn -B verify` 耗时 | 98 s | 126 s（02:06 min，含 MySQL 8 集成测试） | +28 s |
| `agent-base` tests | 1176 | 1200 | +24（W3 新增/扩展用例） |
| `agent-base-memory` tests | 247 | 247 | 0 |
| 合计 tests / skipped | 1423 / 0 | **1447 / 0** | +24 |
| JaCoCo LINE `agent-base` | 14874/17608 = 0.8447 | 15628/18744 = **0.8338** | 覆盖率门（0.78）通过 |
| JaCoCo BRANCH `agent-base` | 6997/9603 = 0.7286 | 7254/10049 = **0.7219** | — |
| JaCoCo LINE `agent-base-memory` | 3406/4140 = 0.8227 | 3406/4140 = **0.8227** | 未改动 memory 模块 |
| JaCoCo BRANCH `agent-base-memory` | 1649/2273 = 0.7255 | 1649/2273 = **0.7255** | — |
| `core.run` LINE / BRANCH | 1672/1891 = 0.8842 / 577/785 = 0.7350 | 2170/2560 = **0.8477** / 726/1047 = **0.6934** | W3 新增 relay/maintenance/worker 类；W6 门禁前需补测 |
| HTTP 端点 | 44 | 44 | 未增删路由 |
| `.env.example` 有效键 | 200 | **215**（+15 个队列/worker/维护键） | `contracts/env.contract.json` 同步，`gen_env_catalog.py --check` OK |
| SSE 事件类型 | 8 | 8 | 未增删事件 |
| `CoreStoreDdl` 迁移 | 0011–0014 | 0011–0014 | 未改表/迁移 |

W3 新增/扩展测试实测（surefire）：

- `SettingsRunTest` +2（W3 默认值/覆盖/queue 模式校验）、`RunOutboxRelayTest` 3、`RunMaintenanceTest` 4、`RunWorkerTest` 2、`RunQueueConsumerTest` 3、`RunQueuePublisherTest` 2、`RunHealthTest` 3、`RunWorkerMainTest` 1（合计 20 个单测/配置用例）
- `MysqlRunQueueIntegrationTest` 4（真 MySQL 8：T17 outbox 两阶段/退避/dead/inflight 自愈/stale queued 重发；T2/T20 drain 优雅让出 attempt 净不变并从 cursor 续跑；T21 线程墓碑取消 running/paused 与迟到提交拒绝；reaper/interrupted TTL/保留期/Finalizer 补跑）

W3 新增命令：

```bash
# 真 MySQL 8 集成测试（以独立端口 3307 为例；CI java job 用 3306 服务容器）
CHECKPOINTER_MYSQL_HOST=127.0.0.1 CHECKPOINTER_MYSQL_PORT=3307 \
CHECKPOINTER_MYSQL_USER=root CHECKPOINTER_MYSQL_PASSWORD=agent_test_pw \
CHECKPOINTER_MYSQL_DATABASE=agent_base_test REQUIRE_MYSQL_IT=true \
mvn -B -pl agent-base -am -Dtest='MysqlRunQueueIntegrationTest' \
  -Dsurefire.failIfNoSpecifiedTests=false -Djacoco.skip=true test

# W3 全量验证（含 MySQL 8 集成测试 + JaCoCo 门）
CHECKPOINTER_MYSQL_HOST=127.0.0.1 CHECKPOINTER_MYSQL_PORT=3307 \
CHECKPOINTER_MYSQL_USER=root CHECKPOINTER_MYSQL_PASSWORD=agent_test_pw \
CHECKPOINTER_MYSQL_DATABASE=agent_base_test REQUIRE_MYSQL_IT=true \
mvn -B verify
```

## W4 后

> 采集时间：2026-12-30；工作树含 W4 改动（`/v1/runs*` 协议面、提交视图 SSE、live 桥、run_inputs 与严格契约）；本地 JDK 21.0.3 + Maven 3.9.6 `mvn.cmd`。
> 真 MySQL 8 集成测试：临时 MySQL 8.0.43（端口 3307，库 `agent_base_test`），`CHECKPOINTER_MYSQL_*` + `REQUIRE_MYSQL_IT=true` 运行；`mvn -B verify` 含全部 26 个 MySQL 8 集成用例（0 skipped）。

| 项 | W3 后 | W4 后 | 变化 |
|---|---|---|---|
| `mvn -B verify` 耗时 | 126 s | 110 s（01:50 min，含 MySQL 8 集成测试） | -16 s |
| `agent-base` tests | 1200 | 1233 | +33（W4 新增/扩展用例） |
| `agent-base-memory` tests | 247 | 247 | 0（`MemoryContractsOpenApiCoverageTest` 注册 `RunsRoutes` 后仍 1 个用例） |
| 合计 tests / skipped | 1447 / 0 | **1480 / 0** | +33 |
| JaCoCo LINE `agent-base` | 15628/18744 = 0.8338 | 16287/19579 = **0.8319** | 覆盖率门（0.78）通过 |
| JaCoCo BRANCH `agent-base` | 7254/10049 = 0.7219 | 7572/10513 = **0.7203** | — |
| JaCoCo LINE `agent-base-memory` | 3406/4140 = 0.8227 | 3406/4140 = **0.8227** | 未改动 memory 模块 |
| `core.run` LINE / BRANCH | 2170/2560 = 0.8477 / 726/1047 = 0.6934 | 2311/2728 = **0.8471** / 807/1157 = **0.6975** | W4 新增裁剪/列表；W6 门禁前需补测 |
| HTTP 端点 | 44 | **54**（+`/v1/runs*` 9 个 + `/v1/usage`） | `contracts/openapi.yaml` 同步 |
| `.env.example` 有效键 | 215 | **220**（+5 个 live/SSE/裁剪键） | `contracts/env.contract.json` 同步，`gen_env_catalog.py --check` OK |
| SSE 事件类型 | 8 | **9**（+`run`；`done`/`error` 可选 `run_id`；`error.code` +`run_conflict`） | `contracts/events.schema.json` 同步 |
| `CoreStoreDdl` 迁移 | 0011–0014 | **0011–0015**（+`0015_run_inputs`） | 真 MySQL 迁移测试同步 |

W4 新增/扩展测试实测（surefire）：

- `RunsRoutesTest` 11、`RunEventStreamTest` 8、`RunLiveBridgeTest` 5、`RunInlineDispatcherTest` 2、`RunCommitterPruneTest` 1、`SettingsRunTest` W4 用例 1、`OpenApiStrictLintTest` 2（合计 30 个单测/契约用例；`EventsSchemaTest` 扩展 run/run_id/run_conflict 分支）
- `MysqlRunProtocolIntegrationTest` 3（真 MySQL 8：`run_inputs` 同事务往返、`listRunsByUser` 键集分页与过滤、`pruneRunEvents` 水位推进）
- 契约 6 连变异：`drop-openapi-path` / `add-unregistered-endpoint` / `event-type-flip` / `event-required-drop` / `env-add-key` / `openapi-core-schema-unstrict` 全部 RED（`python scripts/contracts/contract_mutation_check.py --tmp-dir D:/agent-base-plan/mut-tmp`，79s）

W4 新增命令：

```bash
# W4 契约与 lint（OpenAPI 双向覆盖 + 核心资源递归严格 schema + SSE + env）
mvn -B -pl agent-base -am -Dtest='ContractsOpenApiCoverageTest,OpenApiStrictLintTest,EventsSchemaTest,EnvContractTest' \
  -Dsurefire.failIfNoSpecifiedTests=false -Djacoco.skip=true test

# W4 路由/SSE/桥/执行器测试
mvn -B -pl agent-base -am -Dtest='RunsRoutesTest,RunEventStreamTest,RunLiveBridgeTest,RunInlineDispatcherTest,RunCommitterPruneTest' \
  -Dsurefire.failIfNoSpecifiedTests=false -Djacoco.skip=true test

# 契约 6 连变异（纯 Python 3 标准库，需 JDK 21 + Maven）
python scripts/contracts/contract_mutation_check.py --tmp-dir D:/agent-base-plan/mut-tmp

# W4 全量验证（含真 MySQL 8 集成测试 + JaCoCo 门）
CHECKPOINTER_MYSQL_HOST=127.0.0.1 CHECKPOINTER_MYSQL_PORT=3307 \
CHECKPOINTER_MYSQL_USER=root CHECKPOINTER_MYSQL_PASSWORD=agent_test_pw \
CHECKPOINTER_MYSQL_DATABASE=agent_base_test REQUIRE_MYSQL_IT=true \
mvn -B verify
```

## W5 后

> 采集时间：2026-12-30；工作树含 W5 改动（LlmCallObserver/UsageRecorder 计量、Compaction/memory_capture 归属、MySqlPools socketTimeout/关池顺序、EnvKeyCatalog sampleValue 逐键门禁与 TOOL_*/LANGSMITH_* 配置补齐）；本地 JDK 21.0.3 + Maven 3.9.6 `mvn.cmd`。
> 真 MySQL 8 集成测试：临时 MySQL 8.0.43（端口 3307，库 `agent_base_test`），`CHECKPOINTER_MYSQL_*` + `REQUIRE_MYSQL_IT=true` 运行；`mvn -B verify` 含全部 26 个 MySQL 8 集成用例（0 skipped）。

| 项 | W4 后 | W5 后 | 变化 |
|---|---|---|---|
| `mvn -B verify` 耗时 | 110 s | 112 s（01:50 min，含 MySQL 8 集成测试） | +2 s |
| `agent-base` tests | 1233 | 1252 | +19（W5 新增/扩展用例） |
| `agent-base-memory` tests | 247 | 247 | 0 |
| 合计 tests / skipped | 1480 / 0 | **1499 / 0** | +19 |
| JaCoCo LINE `agent-base` | 16287/19579 = 0.8319 | 16723/20029 = **0.8349** | 覆盖率门（0.78）通过 |
| JaCoCo BRANCH `agent-base` | 7572/10513 = 0.7203 | 7795/10768 = **0.7239** | — |
| JaCoCo LINE `agent-base-memory` | 3406/4140 = 0.8227 | 3406/4140 = **0.8227** | 未改动 memory 模块 |
| `core.run` LINE / BRANCH | 2311/2728 = 0.8471 / 807/1157 = 0.6975 | 2318/2743 = **0.8451** / 809/1169 = **0.6920** | W5 仅加 `insertUsageRecords` 默认/实现；W6 门禁前需补测 |
| HTTP 端点 | 54 | **54**（W5 不新增端点） | `/health` 增 `usage` 组件；`/metrics` 增 usage recorder 指标 |
| `.env.example` 有效键 | 220 | **225**（+5 `USAGE_*`） | `contracts/env.contract.json` 同步，`gen_env_catalog.py --check` OK |
| SSE 事件类型 | 9 | **9**（W5 不改事件） | `contracts/events.schema.json` 不变 |
| `CoreStoreDdl` 迁移 | 0011–0015 | **0011–0015**（W5 不改迁移） | 真 MySQL 迁移测试保持通过 |

W5 新增/扩展测试实测（surefire）：

- `LlmCallObserverTest` 5（每候选计时/ok/errorKind/fallbackIndex/双计防护）、`UsageRecorderTest` 5（批刷/队列满丢弃/失败降级/窗口自愈/close drain）、`TaskHandlersCaptureTest` 3（memory_capture source 与 dispatchCapture 队列/本地分支）、`CompactionUsageSourceTest` 1（compaction source 归属）、`SettingsUsageTest` 2、`EnvKeyCatalogParameterizedTest` 2（225 键 sampleValue 逐键消费 + 非默认示例值）、`RunsRoutesTest` +1（签名身份用量隔离）、`MySqlPoolsConfigTest` 扩展 socketTimeout/closeAll 断言
- 真 MySQL 8 集成测试 26 用例（W5 未新增 IT，沿用 W1–W4 的 11 + 4 + 3 + 4 + 4）

W5 新增命令：

```bash
# W5 计量/配置定向测试
mvn -B -pl agent-base -am -Dtest='LlmCallObserverTest,UsageRecorderTest,TaskHandlersCaptureTest,CompactionUsageSourceTest,SettingsUsageTest,EnvKeyCatalogParameterizedTest,MySqlPoolsConfigTest' \
  -Dsurefire.failIfNoSpecifiedTests=false -Djacoco.skip=true test

# env 契约生成校验
python scripts/contracts/gen_env_catalog.py --check

# W5 全量验证（含真 MySQL 8 集成测试 + JaCoCo 门）
CHECKPOINTER_MYSQL_HOST=127.0.0.1 CHECKPOINTER_MYSQL_PORT=3307 \
CHECKPOINTER_MYSQL_USER=root CHECKPOINTER_MYSQL_PASSWORD=agent_test_pw \
CHECKPOINTER_MYSQL_DATABASE=agent_base_test REQUIRE_MYSQL_IT=true \
mvn -B verify
```

## W6 后

> 采集时间：2026-12-30；工作树含 W6 改动（版本单源 0.6.0、release profile、staging Gate、OSV/CycloneDX、PIT、JaCoCo 0.80 + 新类 includes、Docker ARG REVISION、e2e 脚本与 CI job、ADR-018/019、文档收口）；本地 JDK 21.0.3 + Maven 3.9.6 `mvn.cmd`。
> 真 MySQL 8 集成测试：临时 MySQL 8.0.43（端口 3307，库 `agent_base_test`），`CHECKPOINTER_MYSQL_*` + `REQUIRE_MYSQL_IT=true` 运行；`mvn -B verify` 含全部 26 个 MySQL 8 集成用例（0 skipped）、failsafe `VersionInfoIT` 1 与 PIT 变异门。

| 项 | W5 后 | W6 后 | 变化 |
|---|---|---|---|
| `mvn -B verify` 耗时 | 112 s | 169 s（02:49 min，含 PIT 48 s） | +57 s |
| `agent-base` tests | 1252 | 1292 | +40（W6 新增/扩展用例，含 Redis stream IT +1） |
| `agent-base-memory` tests | 247 | 247 | 0 |
| 合计 tests / skipped | 1499 / 0 | **1539 / 0** | +40 |
| failsafe `VersionInfoIT` | — | **1 / 0 skipped** | 新增版本一致性 IT |
| JaCoCo LINE `agent-base` | 16723/20029 = 0.8349 | 17123/20129 = **0.8507** | 全局门 0.80 通过 |
| JaCoCo BRANCH `agent-base` | 7795/10768 = 0.7239 | 7988/10810 = **0.7389** | — |
| JaCoCo LINE `agent-base-memory` | 3406/4140 = 0.8227 | 3403/4140 = **0.8220** | 门 0.80 通过（3 行波动） |
| `core.run` LINE / BRANCH | 2318/2743 = 0.8451 / 809/1169 = 0.6920 | 2465/2743 = **0.8987** / 928/1169 = **0.7938** | W6 新分支测试覆盖 |
| 新类 includes 聚合 LINE / BRANCH | — | **3143/3483 = 0.9024 / 1191/1509 = 0.7893** | 门 LINE 0.85 / BRANCH 0.75 通过 |
| PIT `core.run` 变异分 | — | **1240 变异 / 762 杀 = 61%**（test strength 81%，Line Coverage 68%，48 s） | 阈值 ≥60 通过 |
| HTTP 端点 | 54 | **54**（W6 不新增端点） | — |
| `.env.example` 有效键 | 225 | **225**（W6 不改键集合） | `gen_env_catalog.py --check` OK |
| SSE 事件类型 | 9 | **9**（W6 不改事件） | — |
| `CoreStoreDdl` 迁移 | 0011–0015 | **0011–0015**（W6 不改迁移） | 真 MySQL 迁移测试保持通过 |
| 版本 / SBOM | 0.5.0 基线 | **0.6.0**；`agent-base/target/bom.json` 83 组件、`agent-base-memory/target/bom.json` 84 组件（全部 `scope=required`） | CycloneDX 2.9.1；Spring Boot 4.2.1 依赖树 |

W6 新增/扩展测试实测（surefire + failsafe）：

- `VersionTest` 2、`VersionInfoIT` 1（failsafe：以 `Version.VERSION` 为期望校验 JAR manifest `Implementation-Version`、jar 内 `version.properties` 无占位符、`java -cp target/agent-base-0.6.0.jar io.github.paopaonb666.agentbase.Version` 输出 `0.6.0`）
- `RunStoreDefaultsTest` 2、`UsageLedgerTest` 1、`RunRelayRunnerTest` 2、`MemoryRunStoreBranchesTest` 6、`RunServiceBranchesTest` 7、`RunQueueEdgeTest` 6、`RunLiveBridgeTest` 9、`RunEventStreamTest` 12、`RunWorkerMainTest` 6、`RedisServiceIntegrationTest` 8（真 Redis stream `XADD`/`XREAD 0-0` 回放 +1）
- 真 MySQL 8 集成测试 26 用例（W6 未新增 IT，沿用 W1–W4 的 11 + 4 + 3 + 4 + 4）
- 新类 includes 逐类：`core.run` 0.8987/0.7938、`runqueue` 0.9740/0.8333、`RunEventStream` 0.9196/0.8036、`RunLiveBridge` 0.9881/0.8095、`RunsRoutes` 0.8839/0.7391、`RunWorkerMain` 0.8261/0.8000、`EnvKeyCatalog` 1.0000/1.0000（规则按 includes 聚合计算：0.9024/0.7893）

W6 发布/脚本本地验证实测：

- 依赖升级（清除 OSV 基线 HIGH/CRITICAL）：Spring Boot 3.3.13 → **4.2.1**（Spring Framework 7.1.1、Tomcat 11.0.30、Netty 4.2.22.Final、Lettuce 7.8.0.RELEASE、amqp-client 5.37.1、Jackson 3.1.9；Jackson 2 为 2.21.9）；显式管理 `opennlp-tools` 2.5.14、`protobuf-java` 3.25.9；`junit-bom` 前置保持 JUnit 5.10.5（与 PIT 1.17.4/1.2.1 兼容）。两模块 SBOM 83/84 组件，经 OSV querybatch 对全部组件预查 **0 漏洞**（原 53 条 HIGH/CRITICAL 阻断清零）；真实 osv-scanner 由 CI `sbom-osv` job 执行。
- `staging_gate.sh`：本轮依赖升级后本地验证 `mvn -B -Prelease -DskipTests -Dgpg.skip=true package` 通过（两模块主/sources/javadoc 制品、flatten 展开、Boot 4.2.1 repackage）；完整 staging 消费者 Gate（空目录消费者 `dependency:resolve` + `java -cp Version`）由 CI `release-dry-run` 使用全新临时 stage 仓库实跑。
- `osv_gate.py`：本地无 osv-scanner，使用伪造 osv-scanner 输出验证判定逻辑——HIGH/CRITICAL 退出 1（含 CVSS3 9.8 → CRITICAL、database_specific HIGH），仅 LOW 退出 0；升级后两模块 SBOM 经 OSV API 预查 0 漏洞，真实扫描由 CI `sbom-osv` job 执行。
- e2e：Spring Boot 4.2.1 exec jar 本地冒烟 `/health` 200；`run_protocol_e2e.py --tier inline`（memory 后端 + `mock_llm_stdlib.py`）通过（`frames=5 types=['run','step','delta','step','done']`，usage/跨用户 404 均通过）；`tree_check.py` 消息树 16 项本地通过；`scripts/e2e/run_e2e.sh` 语法检查通过；定向停机门/Redis 用例 21 通过。queue live/off 与真 SIGTERM drain 需真 RabbitMQ，本地无 broker，由 CI `e2e` job（MySQL 8 + Redis 7 + RabbitMQ 3 服务容器）实跑；已修复 `LettuceRedisService.xadd` 参数顺序与 `MySqlPools` 关池/worker drain 竞态。
- Docker 镜像未本地构建（Docker daemon 不可用）；CI `docker` job 以 `--build-arg REVISION=0.6.0` 构建并校验 `org.opencontainers.image.version` label。

W6 新增命令：

```bash
# W6 全量验证（真 MySQL 8 + JaCoCo 0.80/新类 includes + failsafe VersionInfoIT + PIT core.run≥60）
CHECKPOINTER_MYSQL_HOST=127.0.0.1 CHECKPOINTER_MYSQL_PORT=3307 \
CHECKPOINTER_MYSQL_USER=root CHECKPOINTER_MYSQL_PASSWORD=agent_test_pw \
CHECKPOINTER_MYSQL_DATABASE=agent_base_test REQUIRE_MYSQL_IT=true \
mvn -B verify

# 预发布 staging 消费者 Gate（REV 缺省读 pom <revision>）
bash scripts/release/staging_gate.sh 0.6.0

# SBOM + OSV 门
mvn -B -DskipTests package
python3 scripts/release/osv_gate.py

# e2e 全套（真 MySQL/Redis/RabbitMQ；本地无 broker 时可 E2E_SKIP_QUEUE=1）
bash scripts/e2e/run_e2e.sh

# 版本制品自检
unzip -p agent-base/target/agent-base-0.6.0.jar META-INF/MANIFEST.MF | grep Implementation-Version
java -cp agent-base/target/agent-base-0.6.0.jar io.github.paopaonb666.agentbase.Version
```
