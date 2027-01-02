# ADR-025：Postgres 保留参考实现，生产存储统一 MySQL 8

- 状态：已采纳（W22 / P1-6）
- 日期：2027-01-01

## 决策

1. `PostgresCoreStore` / `PostgresDialect` 保留为 W13 的参考实现与 SPI 边界验证，不承诺生产支持；生产部署统一使用 MySQL 8（`CHECKPOINTER_BACKEND=mysql`）。
2. 生产备份恢复以 MySQL 为唯一基线：`scripts/backup_mysql.sh`（加密 + 校验和 + binlog 坐标）、`scripts/restore_drill.sh`、`scripts/pitr_drill.sh`。
3. 迁移 checksum 漂移 fail-fast：已应用迁移的 SQL 定义变更会在启动时抛 `schema migration checksum mismatch`，禁止带漂移库静默启动；失败迁移不记录版本，修复后重跑只补未应用项（语句需保持幂等）。
4. 若未来需要正式支持 Postgres，需另立 ADR 补齐 RunStore / Memory / Checkpointer 实现与真实 PG 集成测试，不在当前生产承诺范围内。
