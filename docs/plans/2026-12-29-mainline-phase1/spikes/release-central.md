# W0 发布前置 spike：Maven Central（Central Portal）与 staging 消费者 Gate

> 状态：W0 调研/设计稿；**本 spike 未执行任何发布动作**（未打 tag、未 deploy、未写任何触发真实发布的 workflow）。
> 目标制品：`io.github.paopaonb666:agent-base:0.6.0` 与 `io.github.paopaonb666:agent-base-memory:0.6.0`。
> 实施归属：插件/元数据/发布 workflow 在 W6 接入；本单只补齐根 `pom.xml` 的 `url/licenses/developers/scm` 元数据。

## 1. 前置清单（W0 需人工确认，不阻塞 W1–W5）

1. **命名空间所有权**：Central Portal 发布 `io.github.paopaonb666` 需先用 GitHub 账号 `paopaonb666` 完成命名空间验证（Central Portal → Namespaces → 按提示创建验证仓库/记录）。若账号改名或组织迁移，groupId 需同步评估。
2. **GPG 密钥**：生成 RSA 4096（或 ed25519 兼容）签名密钥并上传公钥到 `keys.openpgp.org` / `keyserver.ubuntu.com`；私钥 ASCII-armored 存入 GitHub Actions secret，口令单独存 secret。
3. **CI secrets 建议命名**：
   - `MAVEN_CENTRAL_USERNAME` / `MAVEN_CENTRAL_TOKEN`（Central Portal user token，用于发布插件）
   - `GPG_PRIVATE_KEY` / `GPG_PASSPHRASE`
   - `NVD_API_KEY`（现有 dependency-check job 已使用）
4. **版本策略**：tag 形如 `v0.6.0`；workflow 统一 `REV="${GITHUB_REF_NAME#v}"` 剥 `v` 前缀，并校验根 pom `<revision>`（W6 引入）== `REV`。

## 2. 插件与绑定建议（W6 落地）

| 插件 | 建议版本 | 绑定/配置 | 说明 |
|---|---|---|---|
| `maven-gpg-plugin` | 3.2.7 | `verify` 阶段 `sign`，仅 `release` profile | CI 私钥来自 secret；`--batch --yes --pinentry-mode loopback` |
| `maven-source-plugin` | 3.3.1 | `package` 阶段 `jar-no-fork` | 产出 `-sources.jar` |
| `maven-javadoc-plugin` | 3.11.2 | `package` 阶段 `jar` | `<doclint>none</doclint>`（避免百文件 doclint 阻断） |
| `flatten-maven-plugin` | 1.7.0 | `process-resources` `flatten` + `clean` `flatten.clean`；`resolveCiFriendliesOnly` | 解决 `${revision}` / `${project.version}` 在发布 POM 的展开；消费者测试核实无 `${...}` 残留 |
| `central-publishing-maven-plugin` | 0.6.0（或等价 Central Portal 发布插件） | `release` profile，`publishingServerId=central`，`autoPublish=false` | 推荐 Central Portal 路线；若仍用 OSSRH staging，则 `<distributionManagement>` 指向 OSSRH 并在 Portal 迁移期核对可用性 |

`flatten-maven-plugin` 兼容性风险：子模块 `<parent><version>` 当前硬编码 `0.5.0`，W6 改为 `${revision}` 后必须用 flatten 生成 `.flattened-pom.xml` 并在 staging 消费者项目验证依赖解析；W0 仅记录风险，不改版本号（仍 0.5.0）。

## 3. 预发布 staging 消费者 Gate（发布前必须通过）

在打 tag / 发布前，CI（及 `docs/releasing.md` 的 `release-dry-run` job）执行：

1. `mvn -Prelease -Drevision=<REV> install -Dmaven.repo.local=/tmp/stage-repo`（**不触网发布**；GPG 可仅 `verify` 签名或跳过实际 deploy）。
2. 在空目录生成只含 `pom.xml` 的消费者项目：
   - 依赖 `io.github.paopaonb666:agent-base:<REV>` 与 `io.github.paopaonb666:agent-base-memory:<REV>`；
   - `<repositories>` 指向 `file:///tmp/stage-repo`；
   - 断言 `mvn -q dependency:resolve` 成功（flattened POM 无 `${project.version}` 残留）。
3. 断言 staging 仓库中存在 `-javadoc.jar` 与 `-sources.jar`；`java -cp <jar> io.github.paopaonb666.agentbase.Version` 输出 == `REV`（版本单源，W6 接入）。
4. **通过才允许打 Central tag**；发布后匿名下载 job 仅作确认——Central 制品不可撤回，失败只能升版本（如 0.6.1），文档写明。

## 4. Tag workflow 草案结构（W6 创建，本单不建）

```yaml
on:
  push:
    tags: ["v*"]
jobs:
  verify:
    steps:
      - checkout（fetch-depth: 0）
      - setup-java 21 + cache maven
      - run: REV="${GITHUB_REF_NAME#v}"; test "$REV" = "$(pom 中 revision)"
      - run: staging gate（§3）
      - run: release-dry-run（docs/releasing.md 命令实跑）
  publish:
    needs: verify
    steps:
      - gpg import（secrets）
      - mvn -Prelease -Drevision=$REV deploy（Central Portal 插件）
  confirm:
    needs: publish
    steps:
      - 空目录匿名消费者 POM + mvn -q dependency:resolve（仅确认，不阻断已发布事实）
```

## 5. 现有 pom 缺口清单

| 项 | 当前（W0 前） | W0 后 | W6 待补 / 风险 |
|---|---|---|---|
| `<url>` / `<licenses>` / `<developers>` / `<scm>` | 缺失 | 已补（Apache-2.0；scm 指向 GitHub，tag=HEAD） | 无需变更（核对与最终仓库地址一致） |
| `<distributionManagement>` / Central 插件 | 缺失 | 缺失（W0 不发布） | 选 Central Portal 插件或 OSSRH；决定 `autoPublish` |
| 版本单源 `${revision}` | 硬编码 0.5.0（父/子模块） | 硬编码 0.5.0（W0 不改版本） | W6 改 `${revision}=0.6.0` + flatten + `VersionInfoIT` |
| gpg/source/javadoc 插件 | 缺失 | 缺失 | W6 接入 `release` profile；`doclint none` |
| tag workflow / secrets | 无 | 无（仅设计稿） | W6 建 workflow；先完成命名空间与 GPG 确认 |
| 消费者解析验证 | 无 | 无 | W6 staging gate + `release-dry-run` CI job |

## 6. 结论

- W0 只补齐不触发布的 pom 元数据并冻结本设计稿；**未执行任何发布动作**。
- W6 开工前需确认：命名空间验证已完成、GPG/Portal secrets 已配置、Central Portal 发布插件路线选定。
- 若 Central 外部前置未就绪，W6 代码/文档/测试仍可完成，仅发布 job 延后；不得以 JitPack 冒充 Central 验收。
