# ADR-023：存储方言、备份恢复与多实例 HA 基线

- 状态：已采纳（W13，分阶段）
- 日期：2026-12-31

## 决策

1. 迁移 0016 新增审批/审计/预算/worker 实例表；迁移只做加法，默认租户 `default`。
2. 新增 `ClusterCoordinator` 角色租约（单进程参考实现），为 maintenance/relay leader 选举提供接口。
3. 新增 `scripts/restore_drill.sh` 备份→恢复→表数量校验演练脚本；CI 可接入。
4. 新增 `docker-compose.ha.yml`（2 API + 2 worker + MySQL/Redis/RabbitMQ）。
5. PostgreSQL 存储实现与完整 SQL 方言抽象为后续阶段（当前保留 MySQL 默认与 SPI 边界）。
