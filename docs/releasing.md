# 发布手册（0.6.0）

> 版本：0.6.0（根 `pom.xml` 的 `<revision>` 单源）。
> 本文每条命令都由 CI 实跑：`release-dry-run`（staging 消费者 Gate）、
> `sbom-osv`（OSV 门）、`contracts`（契约门）、`java`（verify + PIT + 覆盖率）、
> `e2e`（真中间件 e2e）。tag workflow 见 `.github/workflows/release.yml`。

## 1. 版本唯一来源

```
根 pom.xml <revision>0.6.0</revision>
   ├─ 子模块 <parent><version>${revision}</version>（flatten-maven-plugin resolveCiFriendliesOnly 展开）
   ├─ agent-base/src/main/resources/version.properties（maven-resources filtering：version=${revision}）
   │    └─ Version.java 读 classpath；缺失 / 为空 / 含 ${ 或 @ 占位符 / 非法 semver 直接抛错，禁回退
   ├─ JAR manifest Implementation-Version=${project.version}（maven-jar-plugin）
   ├─ Docker ARG REVISION（默认 0.6.0）→ 镜像 label org.opencontainers.image.version
   └─ README 版本标记 <!-- version:0.6.0 -->
```

- 发布 tag 规范：`v<major>.<minor>.<patch>`（如 `v0.6.0`）；workflow 统一
  `REV="${GITHUB_REF_NAME#v}"` 剥前缀并校验 `REV == pom <revision>`。
- 版本一致性由 failsafe `VersionInfoIT` 验证：以 classpath `Version.VERSION`
  （由 pom `<revision>` 过滤的 `version.properties`）为期望值，检查 JAR
  manifest `Implementation-Version`、JAR 内 `version.properties` 无未展开
  占位符，并执行 `java -cp agent-base-0.6.0.jar io.github.paopaonb666.agentbase.Version`
  输出 == `Version.VERSION`。

## 2. 发布前本地/CI 验证命令（全部可执行）

```bash
# 0) 全量测试 + JaCoCo 0.80 + 新类 includes（LINE≥0.85/BRANCH≥0.75）+ PIT core.run≥60
#    CI java job 带 MySQL/Redis/RabbitMQ 服务容器与 REQUIRE_MYSQL_IT=true
mvn -B verify

# 1) 契约门：env 单源校验 + OpenAPI/SSE/env 契约测试 + 6 连变异全红
python scripts/contracts/gen_env_catalog.py --check
mvn -B -pl agent-base -am \
  -Dtest='ContractsOpenApiCoverageTest,OpenApiStrictLintTest,EventsSchemaTest,EnvContractTest,EnvKeyCatalogParameterizedTest' \
  -Dsurefire.failIfNoSpecifiedTests=false -Djacoco.skip=true test
python scripts/contracts/contract_mutation_check.py

# 2) 预发布 staging 消费者 Gate（不触网发布）
bash scripts/release/staging_gate.sh            # REV 缺省读 pom <revision>
# 或显式：bash scripts/release/staging_gate.sh 0.6.0

# 3) OSV 门（先 package 生成两模块 CycloneDX SBOM）
mvn -B -DskipTests package
python3 scripts/release/osv_gate.py             # HIGH/CRITICAL 非 0；LOW/MEDIUM 仅打印

> 当前 0.6.0 依赖基线（Spring Boot 4.2.1 等，详见 README 质量门）OSV 扫描
> 无 HIGH/CRITICAL；后续新增公告由门禁阻断，不允许加入忽略列表绕过。

# 4) e2e 全套（真 MySQL 8 + Redis 7 + RabbitMQ 3）
python -m pip install httpx fastapi uvicorn
bash scripts/e2e/run_e2e.sh
```

`staging_gate.sh` 步骤（对应 v3 §8.3）：

1. `mvn -B -Prelease -Drevision=<REV> -DskipTests -Dgpg.skip=true install
   -Dmaven.repo.local=<tmp>/stage-repo`（不 deploy、不触网发布）；
2. 断言 `agent-base-<REV>.jar` / `-sources.jar` / `-javadoc.jar` 与
   `agent-base-memory-<REV>.jar` / `-sources.jar` / `-javadoc.jar` 存在，
   两模块 installed POM 无 `${...}` 残留、父 POM 无 `${project.version}` /
   `${revision}` 等 CI-friendly 占位符（flatten 展开校验）；
3. 空目录消费者 POM 依赖两个制品、`<repositories>` 仅指向
   `file://<tmp>/stage-repo`，用独立本地仓库 `mvn -q dependency:resolve`；
4. `java -cp agent-base-<REV>.jar io.github.paopaonb666.agentbase.Version`
   输出 == `<REV>`。

**Gate 通过才允许打 tag / 发布 Central**；任何一步失败不得进入 publish。

## 3. 打 tag 与 Central 发布

前置（仓库 Settings → Secrets，仅维护者配置）：

- Central Portal 命名空间验证完成（`io.github.paopaonb666` 归 GitHub 账号 `paopaonb666`）。
- `MAVEN_CENTRAL_USERNAME` / `MAVEN_CENTRAL_TOKEN`：Central Portal user token。
- `GPG_PRIVATE_KEY`（ASCII-armored 私钥）/ `GPG_PASSPHRASE`：签名密钥与口令；
  公钥已上传 `keys.openpgp.org` / `keyserver.ubuntu.com`。

```bash
# 1) 确认 main 上 CI 全绿、CHANGELOG.md 已更新 [0.6.0]
# 2) 打 tag 并推送（tag workflow 自动执行 verify → publish → confirm）
git tag -a v0.6.0 -m "agent-base 0.6.0"
git push origin v0.6.0
```

`.github/workflows/release.yml`：

- `verify`：`REV="${GITHUB_REF_NAME#v}"` 校验 == pom `<revision>`；在
  MySQL 8 / Redis 7 / RabbitMQ 3 服务容器下跑 `mvn -B verify`（全量测试 +
  JaCoCo + PIT + failsafe + 真 MySQL IT），再实跑
  `scripts/release/staging_gate.sh "$REV"`。
- `publish`（needs verify）：导入 GPG 私钥，`mvn -B -Prelease
  -Drevision=$REV -Dgpg.skip=false deploy`；`central-publishing-maven-plugin`
  绑定 Central Portal（`autoPublish=true`、`waitUntil=validated`），产出
  GPG 签名 + sources + javadoc + flattened POM。
- `confirm`（needs verify, publish）：空目录匿名消费者（独立本地仓库、无凭据）
  `dependency:resolve` 重试等待 Central 可见；**仅作确认**——Central 制品
  不可撤回，确认失败只能升版本（如 0.6.1），不得覆盖同版本。

手工发布等价命令（仅限维护者本地，需 `~/.m2/settings.xml` 配 `<server><id>central</id>`）：

```bash
gpg --batch --import release-private.asc   # 结束后删除临时文件
GPG_PASSPHRASE="$(cat release-gpg-passphrase)" \
  mvn -B -Prelease -Drevision=0.6.0 -Dgpg.skip=false deploy
```

> `gpg.skip` 默认 `true`（release profile 属性），只有 tag workflow/手工发布
> 显式传 `-Dgpg.skip=false` 才签名；staging dry-run 不要求 GPG 私钥。

## 4. 部署顺序（0.6.0 硬性要求，v3 §6.5）

> **禁止 0.5.0 与 0.6.0 同时接流量**：旧进程不认识 `__run_cursor`、不写
> `runs`，混跑会让旧进程的 `REPLACE`/`RunLocks` 覆盖新引擎状态。

1. **停旧流量**：滚动排空并停掉全部 0.5.0 app 与旧 worker；
2. **迁移**：启动 0.6.0 app（或单独执行）触发 `SchemaMigrations` 自举，
   `GET_LOCK('agent_base_schema_migration',30)` 领跑，校验
   `core_schema_versions` 已到 `0015`；
3. **起新版本**：
   - inline 模式：`RUN_EXECUTION_MODE=inline` 起 `agent-base-memory` exec jar；
   - queue 模式：`RUN_EXECUTION_MODE=queue` + `RUN_QUEUE_URL`（必填 fail-fast）
     起 app 与独立 `agent-base-run-worker`（compose `--profile run-worker`）；
   - 健康检查 `/health`：`run_worker`/`run_outbox`/`run_lease` 组件 ok
     （inline 无 worker 组件属正常）；
4. **回滚（反向顺序）**：先停 worker（SIGTERM drain 让出，`stop_grace_period: 45s`）
   → 降 app → 如需回 0.5.0 只回滚代码，数据库新表/新列保留（0.5.0 不认它们
   但不冲突）；`runs` 中未消费数据由 0.6.0 恢复后再降级。

## 5. 流式降级与已知边界（CHANGELOG 同步）

- **queue 模式流式**：默认 `RUN_LIVE_STREAM=redis-stream` 经 Redis Stream
  `run:{id}:live` 逐 token 直播（非持久、at-most-once、不重放），`RunLiveBridge`
  从 `0-0` 读并 1s 巡检 DB 终态兜底关流；`RUN_LIVE_STREAM=off` 或 Redis
  不可用/异常时**诚实降级为提交视图**（`/events` 节点级回放，帧带 `id: seq`）。
  **queue 模式下 `invoke` 实时流为节点粒度，逐 token 直播需 Redis Stream
  或改回 inline**；旧 UI 无需改代码（只读 `event:`/`data:`）。
- **inline 模式**：仅承诺落库/取消/暂停恢复/原子计量，**不承诺崩溃接管**
  （单进程内联执行没有第二个执行者）；`RUN_AUTO_TAKEOVER` 仅 queue 模式承诺。
- **D2 文本修订**：由「Run 落库 + worker 自动接管 + SSE 按 run_id 重连」
  修订为「Run 落库（两种模式都有）＋ **queue 模式**下 worker 自动接管；
  inline 模式仅落库/取消/暂停恢复 ＋ SSE 按 `run_id` 从 `/events` 重连提交
  视图」。
- **线程独占行为变化**：同线程存在 occupying run 时新 invoke 返回 409
  （新路由 `run_conflict`；旧路由映射 `thread_busy`）；旧 `/continue` 非
  miner 模块返回 409 指引 `/v1/runs/{id}/resume`。
- **计量只记不拦**：见 `docs/adr/019-usage-record-only.md`；`runs` 汇总与
  `usage_records WHERE source='run'` 同事务强一致。
- **迁移**：0013 `run_engine`、0014 `usage_ledger`、0015 `run_inputs`；
  0.6.0 与 0.5.0 可共用同一 MySQL 库但不可同时接流量。

## 6. 发布后确认与回滚边界

- Maven Central 制品**不可撤回**；发布后发现缺陷只能升级版本（如 0.6.1）
  并更新文档，不得尝试覆盖同版本或强推重写 tag。
- 若 Central 发布 job 失败但 tag 已打：修复 workflow 后重跑（Central Portal
  按 deployment 状态处理）；不得删除已发布版本。
- 发布后 `confirm` job 失败（Central 同步延迟/签名校验）先查 Portal
  deployment 状态；确认失败升 0.6.1，不阻断已发布事实。
