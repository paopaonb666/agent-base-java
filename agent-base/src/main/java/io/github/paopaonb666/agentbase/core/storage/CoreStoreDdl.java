package io.github.paopaonb666.agentbase.core.storage;

import java.util.List;

/**
 * 基座表 DDL（MySQL 单一来源，对应 Python 侧 {@code ddl.py}）。
 *
 * <p>MySQL 侧逐条复制 alembic 0008（thread_index）/ 0009（plan_snapshots）/
 * 0010（message_nodes、tree_pointers）/ 0012（outbox_events、
 * task_idempotency）；运行时由 {@link MysqlCoreStore} 构造期惰性自举。
 * DDL 字面量与 alembic 迁移保持逐字符一致（含反引号与 ENGINE/CHARSET
 * 尾缀），便于对照评审。ADR-016 起 sqlite 后端已移除。
 *
 * <p>MySQL 约束：带小数精度的时间列，{@code DEFAULT CURRENT_TIMESTAMP}
 * 必须写同样精度（{@code TIMESTAMP(6)} 配 {@code CURRENT_TIMESTAMP(6)}），
 * 否则报 1067 Invalid default value；保留字（如 {@code cursor}）作列名时
 * 必须反引号。
 */
final class CoreStoreDdl {

    private CoreStoreDdl() {}

    /** thread_index 的 MySQL DDL（逐条复制 alembic 0008）。 */
    static final String MYSQL_THREAD_INDEX = """
            CREATE TABLE IF NOT EXISTS `thread_index` (
              `thread_id` VARCHAR(190) NOT NULL,
              `user_id` VARCHAR(64) NOT NULL,
              `module` VARCHAR(64) NOT NULL DEFAULT '',
              `title` LONGTEXT NOT NULL,
              `created_at` TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
              `updated_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
              PRIMARY KEY (`thread_id`),
              KEY `idx_thread_index_user` (`user_id`, `module`, `updated_at`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""";

    /** plan_snapshots 的 MySQL DDL（逐条复制 alembic 0009）。 */
    static final String MYSQL_PLAN_SNAPSHOTS = """
            CREATE TABLE IF NOT EXISTS `plan_snapshots` (
              `thread_id` VARCHAR(190) NOT NULL,
              `module` VARCHAR(64) NOT NULL DEFAULT '',
              `tasks_json` LONGTEXT NOT NULL,
              `cursor` BIGINT NOT NULL DEFAULT 0,
              `replans` BIGINT NOT NULL DEFAULT 0,
              `updated_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
              PRIMARY KEY (`thread_id`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""";

    /** message_nodes 的 MySQL DDL（逐条复制 Python ddl.py 的 _MESSAGE_NODES_MYSQL，
     * 含 alembic 0010 的两枚索引——与仓库"惰性建表先行 + IF NOT EXISTS 幂等"惯例一致）。 */
    static final String MYSQL_MESSAGE_NODES = """
            CREATE TABLE IF NOT EXISTS `message_nodes` (
              `node_id` VARCHAR(32) NOT NULL,
              `seq` BIGINT NOT NULL DEFAULT 0,
              `thread_id` VARCHAR(190) NOT NULL,
              `parent_id` VARCHAR(32) NULL,
              `msg_id` VARCHAR(64) NOT NULL DEFAULT '',
              `role` VARCHAR(16) NOT NULL,
              `content` LONGTEXT NOT NULL,
              `content_json` INT NOT NULL DEFAULT 0,
              `tool_calls_json` LONGTEXT NOT NULL,
              `tool_call_id` VARCHAR(64) NOT NULL DEFAULT '',
              `name` VARCHAR(128) NOT NULL DEFAULT '',
              `status` VARCHAR(16) NOT NULL DEFAULT '',
              `attachments_json` LONGTEXT NOT NULL,
              `label` VARCHAR(120) NOT NULL DEFAULT '',
              `starred` INT NOT NULL DEFAULT 0,
              `archived` INT NOT NULL DEFAULT 0,
              `created_at` TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
              `deleted_at` TIMESTAMP NULL,
              PRIMARY KEY (`node_id`),
              KEY `idx_nodes_thread` (`thread_id`, `seq`),
              KEY `idx_nodes_parent` (`thread_id`, `parent_id`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""";

    /** tree_pointers 的 MySQL DDL（逐条复制 Python ddl.py 的 _TREE_POINTERS_MYSQL）。 */
    static final String MYSQL_TREE_POINTERS = """
            CREATE TABLE IF NOT EXISTS `tree_pointers` (
              `thread_id` VARCHAR(190) NOT NULL,
              `current_node_id` VARCHAR(32) NOT NULL,
              `updated_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
              PRIMARY KEY (`thread_id`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""";

    /** outbox_events 的 MySQL DDL（对齐 Python ddl.py / alembic 0012，WP2 条目 23）。 */
    static final String MYSQL_OUTBOX_EVENTS = """
            CREATE TABLE IF NOT EXISTS `outbox_events` (
              `event_id` VARCHAR(32) NOT NULL,
              `event_type` VARCHAR(64) NOT NULL,
              `payload_json` LONGTEXT NOT NULL,
              `status` VARCHAR(16) NOT NULL DEFAULT 'pending',
              `attempts` INT NOT NULL DEFAULT 0,
              `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
              `published_at` TIMESTAMP(6) NULL,
              PRIMARY KEY (`event_id`),
              KEY `idx_outbox_status` (`status`, `created_at`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""";

    /** task_idempotency 的 MySQL DDL（对齐 Python ddl.py / alembic 0012，WP2 条目 24）。 */
    static final String MYSQL_TASK_IDEMPOTENCY = """
            CREATE TABLE IF NOT EXISTS `task_idempotency` (
              `task_id` VARCHAR(128) NOT NULL,
              `status` VARCHAR(16) NOT NULL DEFAULT 'pending',
              `result_ref` VARCHAR(255) NOT NULL DEFAULT '',
              `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
              `updated_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
              PRIMARY KEY (`task_id`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""";

    /** MySQL 建表顺序（运行时惰性执行，{@code CREATE TABLE IF NOT EXISTS} 幂等）。 */
    static final List<String> MYSQL_DDLS = List.of(MYSQL_THREAD_INDEX, MYSQL_PLAN_SNAPSHOTS,
            MYSQL_MESSAGE_NODES, MYSQL_TREE_POINTERS, MYSQL_OUTBOX_EVENTS,
            MYSQL_TASK_IDEMPOTENCY);

    /**
     * 声明式迁移（对齐 Python alembic 0011 / 0012）：Java 侧没有 alembic，
     * 由 {@link MysqlCoreStore} 经 {@link SchemaMigrations} 在首次操作时
     * 按序应用并记录到 {@code core_schema_versions}。语句幂等，全新库与
     * 存量库都能安全执行。
     */
    static final List<SchemaMigrations.Migration> MYSQL_MIGRATIONS = List.of(
            new SchemaMigrations.Migration(
                    "0011_drop_cost_usage",
                    "移除遗留成本账本表（对齐 Python alembic 0011）",
                    List.of("DROP TABLE IF EXISTS `cost_usage`")),
            new SchemaMigrations.Migration(
                    "0012_middleware_tables",
                    "新增 outbox_events 与 task_idempotency（对齐 Python alembic 0012）",
                    List.of(MYSQL_OUTBOX_EVENTS, MYSQL_TASK_IDEMPOTENCY)));
}
