# MySQL 迁移与恢复 Runbook

本 Runbook 对应 ADR-025（Postgres 保留参考实现、生产统一 MySQL 8）与 P1-6。

## 启动期迁移行为

- 服务启动时由 `SchemaMigrations.apply` 在 `GET_LOCK` 互斥下按序执行未应用迁移；版本记录在 `core_schema_versions` / `memory_schema_versions`。
- 已应用迁移的 SQL 定义被修改时，启动 fail-fast 并报 `schema migration checksum mismatch`（同时打印迁移 id 与已记录/当前 checksum），禁止带漂移库启动。
- 单条迁移失败时不记录版本；修复库状态后重启只会重跑未应用迁移（迁移语句必须保持幂等）。

## 漂移/失败处置

1. 记录报错中的迁移 id 与 checksum。
2. 不要手工修改版本表中的 checksum 绕过校验；核对代码发布版本与数据库版本是否匹配。
3. 若发布版本错误：回滚到匹配的代码版本，或在确认数据兼容后按变更评审补一条新迁移（新迁移号从 `0019` 起冻结分配）。
4. 若迁移执行到一半失败：检查已执行的幂等 DDL（`CREATE INDEX IF NOT EXISTS` / 条件列检查），修复根因后重启重试；必要时用 `scripts/backup_mysql.sh` 的备份恢复后再升级。

## 验证与演练

- 单元：`SchemaMigrationsTest` 覆盖顺序应用、已应用跳过、锁重试、checksum 漂移 fail-fast、失败后重试只补未应用迁移。
- 真库集成：`CHECKPOINTER_BACKEND=mysql` 下运行 `MysqlRunStoreIntegrationTest`、`MysqlSchemaIntegrationTest`、`MysqlRunProtocolIntegrationTest` 等（`REQUIRE_MYSQL_IT=true`）。
- 备份恢复：`scripts/restore_drill.sh` 产出 RTO/行数比对报告；`scripts/pitr_drill.sh` 验证 binlog 时间点恢复（需 MySQL 8 `mysqlbinlog`）。
- 生产规模演练证据见 `D:/agent-base-evidence/restore_drill_result.json` 与 `pitr_drill_result.json`。
