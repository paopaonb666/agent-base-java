# 贡献指南

感谢你愿意改进 agent-base-java。本仓库是 `agent-base` 的 Java 21 / Spring Boot 3
实现，定位是"编排之上的治理基座"：契约、安全与可观测性优先于功能数量。提交前
请确认改动符合定位，并跑通下面的质量门。

## 环境

- JDK 21（`pom.xml` 的 `maven.compiler.release=21`，enforcer 要求 Java ≥ 21）
- Maven 3.9+（项目级 `mvn-settings.xml` 提供阿里云 https 镜像与本地仓库配置）
- 可选：Docker（验证容器构建与 compose 配置时需要）
- MySQL 8.0（运行 MySQL 集成测试时需要；当前测试以内存/H2 MySQL 兼容模式替身为主）

```bash
cp .env.example .env                 # 跑需要 LLM 的示例时填 LLM_API_KEY
```

Windows Git Bash 下若 `mvn` 脚本因路径问题启动失败，请显式设置 `JAVA_HOME`
指向 JDK 21 并改用 `mvn.cmd`：

```bash
export JAVA_HOME='C:\Program Files\Java\jdk-21'
export PATH="/c/Program Files/Java/jdk-21/bin:$PATH"
MSYS_NO_PATHCONV=1 mvn.cmd -B -s mvn-settings.xml verify
```

## 质量门（本地必须与 CI 一致）

```bash
mvn -s mvn-settings.xml verify       # JUnit 5 全量测试 + JaCoCo 行覆盖门（0.78）
mvn -B -Powasp org.owasp:dependency-check-maven:check   # 依赖审计（CVSS≥9 fail）
docker compose config --quiet        # 容器/compose 改动时（先 cp .env.example .env）
```

- 全量测试覆盖配置契约、HMAC 签名防重放、SSE 事件帧、混合检索打分、token
  预算修剪、文档切块、线程命名空间、图执行、服务器路由契约等；
- JaCoCo 行覆盖门在 `pom.xml` 的 `check-coverage` execution 中配置；
- CI（`.github/workflows/ci.yml`）包含 `java`（`mvn verify` + memory exec jar
  冒烟）、`java-dependency-check`、`docker` 三个 job；
- `java-dependency-check` 需要仓库 secret `NVD_API_KEY`（dependency-check
  13.0.0 无 key 会因空串 API Key 失败，上游 issue #8715）；未配置时该 job
  以 notice 跳过，配置后自动启用真实审计门。

## 契约优先

- 新能力以**模块**接入：实现 `AgentModule`，不要改 `core/` 的公共契约。
- 修改 `AgentModule` / `ModuleContext` / `MemoryPort` 属于破坏性变更，
  必须附 ADR（`docs/adr/`）并在 `CHANGELOG.md` 标注。
- `AGENT_MODULES` 是唯一开关；不要引入目录扫描或 entry-point 自动发现。
- 失败必须显式：新增配置项要有校验与可行动的报错，不做静默降级。
- 对外行为（HTTP API + SSE 事件契约 + `.env` 配置契约 + 业务表 DDL）以本仓库
  `contracts/` 为唯一权威契约（规范源；Python 仓已冻结为对照实现，见
  `docs/freeze-policy.md`）；契约变更必须与实现、测试同一 PR 更新 `contracts/`
  并通过 CI `contracts` job；差异登记到 `docs/reference-differences.md`。

## 安全地板

- 不引入弱默认密钥；`ENV=production` 下的快速失败校验不得放宽。
- 不降低依赖版本地板；依赖升级必须同时通过 OWASP dependency-check。
- 用户作用域端点必须经 `AuthBackend` 解析身份，不得直接信任裸头。
- 日志、指标、错误信息中不得出现 API key、密码或完整 prompt。
- 发现漏洞请不要开公开 issue，按 [SECURITY.md](SECURITY.md) 私下报告。

## 默认关闭纪律（中间件新能力）

中间件相关的新能力（限流、幂等、任务队列、缓存下沉、新调度任务等）一律遵守
"默认关闭 + 启用即承诺"：

- **默认 `enabled=false`**：关闭时不建立额外连接、不产生额外后台线程；
- **配置键进 `.env.example`**：带中文注释与校验器，非法值启动失败；
- **降级口径显式**：Redis 缺席/故障时的回退行为写进文档与测试；
- **回归锁**：每条新能力配"修复前会失败"的测试，并覆盖默认关闭路径。
