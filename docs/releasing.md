# 发布手册（v0 骨架，W0）

> 状态：W0 建立骨架；完整命令、tag workflow 与 `release-dry-run` 在 W6 补齐。
> 当前版本：0.5.0（根 `pom.xml`）；目标 0.6.0 主干一期在 W6 切换版本单源。

## 1. 版本唯一来源

- 版本号唯一来源：根 `pom.xml`（W6 改为 `${revision}` 属性，当前仍为硬编码 `0.5.0`）。
- 子模块 parent 版本、`Version.java`、JAR manifest、Docker 镜像 label、README 版本标记（W6 引入 `<!-- version:x.y.z -->`）必须与根 pom 一致。
- 发布 tag 规范：`v<major>.<minor>.<patch>`（例：`v0.6.0`）；workflow 内统一 `REV="${GITHUB_REF_NAME#v}"` 剥前缀并校验与 pom 一致。

## 2. 发布步骤（W6 补全为可执行命令）

1. 确认 `main` 上 `mvn -B verify` 全绿、`contracts` job 全绿、`CHANGELOG.md` 已更新。
2. 运行预发布 staging 消费者 Gate（详见 `docs/plans/2026-12-29-mainline-phase1/spikes/release-central.md` §3）：
   - `mvn -Prelease -Drevision=<REV> install -Dmaven.repo.local=/tmp/stage-repo`（不触网发布）；
   - 空目录消费者 POM 指向 `file:///tmp/stage-repo`，`mvn -q dependency:resolve` 成功；
   - `-sources.jar` / `-javadoc.jar` 存在；`java -cp` 版本输出 == `REV`。
3. Gate 通过后打 tag `v<REV>` 并推送；tag workflow 执行 GPG 签名 + Central Portal 发布（W6 创建）。
4. 发布后匿名消费者确认 job 仅作确认；`docs/releasing.md` 的每条命令由 CI `release-dry-run` job 实跑（不触网）。

## 3. 回滚说明

- Maven Central 制品**不可撤回**；发布后发现缺陷只能升级版本（如 0.6.1）并更新文档，不得尝试覆盖同版本。
- 代码回滚遵循 `docs/plans/2026-12-29-mainline-phase1/v3-plan.md` §6.5 混跑升级协议：先停新版本 worker（drain 让出）→ 降级 app → 数据库新表/新列保留；禁止 0.5.0 与 0.6.0 同时接流量。
- 若 Central 发布 job 失败但 tag 已打：修复 workflow 后重跑；不得删除已发布版本或强推重写 tag（需评审并升版本）。

## 4. 待 W6 补齐项

- [ ] 根 pom `${revision}=0.6.0` + flatten + 子模块版本引用
- [ ] gpg/source/javadoc 插件与 Central Portal 发布插件配置
- [ ] `Version.java` 读 classpath `version.properties`（缺失/含 `${` 抛错）+ `VersionInfoIT`
- [ ] Docker `ARG REVISION` 与镜像 label 校验
- [ ] tag workflow 与 `release-dry-run` CI job
- [ ] 预发布 staging gate 脚本/CI job（本手册 §2 命令实跑）
- [ ] OSV-Scanner + CycloneDX SBOM 门
