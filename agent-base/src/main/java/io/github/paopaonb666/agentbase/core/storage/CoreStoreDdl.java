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
              `tenant_id` VARCHAR(64) NOT NULL DEFAULT 'default',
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
              `tenant_id` VARCHAR(64) NOT NULL DEFAULT 'default',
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
              `tenant_id` VARCHAR(64) NOT NULL DEFAULT 'default',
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

    /** runs（W1，v2 §2 + v3 §1 全部新增列/索引）。 */
    static final String MYSQL_RUNS = """
            CREATE TABLE IF NOT EXISTS `runs` (
              `run_id` CHAR(36) NOT NULL,
              `user_id` VARCHAR(64) NOT NULL,
              `module` VARCHAR(64) NOT NULL,
              `graph_module` VARCHAR(64) NOT NULL,
              `thread_id` VARCHAR(190) NOT NULL,
              `kind` VARCHAR(16) NOT NULL,
              `mode` VARCHAR(16) NOT NULL DEFAULT 'chat',
              `profile` VARCHAR(16) NOT NULL DEFAULT 'main',
              `status` VARCHAR(16) NOT NULL,
              `attempt` INT NOT NULL DEFAULT 0,
              `outcome` VARCHAR(24) NULL,
              `lease_owner` VARCHAR(96) NULL,
              `lease_epoch` BIGINT NOT NULL DEFAULT 0,
              `lease_expires_at` TIMESTAMP(6) NULL,
              `heartbeat_at` TIMESTAMP(6) NULL,
              `resume_of` CHAR(36) NULL,
              `consumed_by_run_id` CHAR(36) NULL,
              `turn_node_id` VARCHAR(64) NULL,
              `cancel_requested_at` TIMESTAMP(6) NULL,
              `error_code` VARCHAR(48) NULL,
              `error_message` VARCHAR(512) NULL,
              `prompt_tokens` INT NOT NULL DEFAULT 0,
              `completion_tokens` INT NOT NULL DEFAULT 0,
              `llm_calls` INT NOT NULL DEFAULT 0,
              `last_seq` BIGINT NOT NULL DEFAULT 0,
              `finalized_at` TIMESTAMP(6) NULL,
              `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
              `started_at` TIMESTAMP(6) NULL,
              `ended_at` TIMESTAMP(6) NULL,
              `updated_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
              `dispatch_seq` INT NOT NULL DEFAULT 0,
              `busy_retries` INT NOT NULL DEFAULT 0,
              `queued_at` TIMESTAMP(6) NULL,
              `events_pruned_before_seq` BIGINT NOT NULL DEFAULT 0,
              `finalizer_claim_token` VARCHAR(64) NULL,
              `finalizer_claimed_at` TIMESTAMP(6) NULL,
              `tenant_id` VARCHAR(64) NOT NULL DEFAULT 'default',
              `parent_run_id` CHAR(36) NULL,
              `root_run_id` CHAR(36) NULL,
              `agent_id` VARCHAR(64) NULL,
              PRIMARY KEY (`run_id`),
              UNIQUE KEY `uk_runs_resume_of` (`resume_of`),
              KEY `idx_runs_status_lease` (`status`, `lease_expires_at`),
              KEY `idx_runs_thread_status` (`thread_id`, `status`),
              KEY `idx_runs_user_created` (`user_id`, `created_at`, `run_id`),
              KEY `idx_runs_user_status` (`user_id`, `status`),
              KEY `idx_runs_status_created` (`status`, `created_at`),
              KEY `idx_runs_status_queued` (`status`, `queued_at`),
              KEY `idx_runs_tenant_user` (`tenant_id`, `user_id`, `created_at`),
              KEY `idx_runs_parent` (`parent_run_id`, `created_at`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""";

    /** run_events（W1，v2 §2）。 */
    static final String MYSQL_RUN_EVENTS = """
            CREATE TABLE IF NOT EXISTS `run_events` (
              `run_id` CHAR(36) NOT NULL,
              `seq` BIGINT NOT NULL,
              `attempt` INT NOT NULL,
              `event_type` VARCHAR(16) NOT NULL,
              `event_json` MEDIUMTEXT NOT NULL,
              `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
              PRIMARY KEY (`run_id`, `seq`),
              KEY `idx_run_events_created` (`created_at`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""";

    /** run_steers（W1，v2 §2）。 */
    static final String MYSQL_RUN_STEERS = """
            CREATE TABLE IF NOT EXISTS `run_steers` (
              `id` BIGINT NOT NULL AUTO_INCREMENT,
              `run_id` CHAR(36) NOT NULL,
              `user_id` VARCHAR(64) NOT NULL,
              `kind` VARCHAR(16) NOT NULL DEFAULT 'user',
              `content` MEDIUMTEXT NOT NULL,
              `consumed_at` TIMESTAMP(6) NULL,
              `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
              PRIMARY KEY (`id`),
              KEY `idx_run_steers_pending` (`run_id`, `consumed_at`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""";

    /** usage_records（W1，v2 §2 + v3 §1 attempt 列）。 */
    static final String MYSQL_USAGE_RECORDS = """
            CREATE TABLE IF NOT EXISTS `usage_records` (
              `id` BIGINT NOT NULL AUTO_INCREMENT,
              `run_id` CHAR(36) NULL,
              `user_id` VARCHAR(64) NULL,
              `module` VARCHAR(64) NULL,
              `thread_id` VARCHAR(190) NULL,
              `tenant_id` VARCHAR(64) NOT NULL DEFAULT 'default',
              `source` VARCHAR(24) NOT NULL DEFAULT 'run',
              `profile` VARCHAR(16) NOT NULL,
              `model` VARCHAR(128) NOT NULL,
              `prompt_tokens` INT NOT NULL DEFAULT 0,
              `completion_tokens` INT NOT NULL DEFAULT 0,
              `total_tokens` INT NOT NULL DEFAULT 0,
              `duration_ms` INT NOT NULL DEFAULT 0,
              `ok` TINYINT(1) NOT NULL DEFAULT 1,
              `fallback_index` INT NOT NULL DEFAULT 0,
              `error_kind` VARCHAR(32) NULL,
              `attempt` INT NOT NULL DEFAULT 0,
              `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
              PRIMARY KEY (`id`),
              KEY `idx_usage_run` (`run_id`),
              KEY `idx_usage_user_time` (`user_id`, `created_at`),
              KEY `idx_usage_created` (`created_at`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""";

    /** user_run_guards（W1，v3 §1/§7.1 用户级配额串行门）。 */
    static final String MYSQL_USER_RUN_GUARDS = """
            CREATE TABLE IF NOT EXISTS `user_run_guards` (
              `user_id` VARCHAR(64) NOT NULL,
              PRIMARY KEY (`user_id`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""";

    /** thread_deletions（W1，v3 §1/§6.3 线程删除墓碑）。 */
    static final String MYSQL_THREAD_DELETIONS = """
            CREATE TABLE IF NOT EXISTS `thread_deletions` (
              `thread_id` VARCHAR(190) NOT NULL,
              `deleted_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
              PRIMARY KEY (`thread_id`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""";

    /** run_inputs（W4：创建 run 的输入快照，与 runs 同事务落库）。 */
    static final String MYSQL_RUN_INPUTS = """
            CREATE TABLE IF NOT EXISTS `run_inputs` (
              `run_id` CHAR(36) NOT NULL,
              `message` MEDIUMTEXT NOT NULL,
              `attachments_json` TEXT NOT NULL,
              `parent_node_id` VARCHAR(64) NULL,
              `regenerate` TINYINT(1) NOT NULL DEFAULT 0,
              `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
              PRIMARY KEY (`run_id`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""";

    /** tool_call_records（W11 工具审计；0018 迁移的扩展列依赖本表先存在）。 */
    static final String MYSQL_TOOL_CALL_RECORDS = """
            CREATE TABLE IF NOT EXISTS `tool_call_records` (
              `id` BIGINT NOT NULL AUTO_INCREMENT,
              `call_id` VARCHAR(32) NOT NULL DEFAULT '',
              `thread_id` VARCHAR(190) NOT NULL DEFAULT '',
              `module` VARCHAR(64) NOT NULL DEFAULT '',
              `request_id` VARCHAR(64) NOT NULL DEFAULT '',
              `tool` VARCHAR(128) NOT NULL,
              `args_json` TEXT,
              `result_text` TEXT,
              `status` VARCHAR(16) NOT NULL,
              `error_text` TEXT,
              `duration_ms` INT,
              `created_at` TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
              `tenant_id` VARCHAR(64) NOT NULL DEFAULT 'default',
              `run_id` VARCHAR(64) NOT NULL DEFAULT '',
              `policy_decision` VARCHAR(32) NOT NULL DEFAULT '',
              `approval_id` VARCHAR(64) NOT NULL DEFAULT '',
              `sandbox_id` VARCHAR(64) NOT NULL DEFAULT '',
              `args_digest` CHAR(64) NOT NULL DEFAULT '',
              `result_digest` CHAR(64) NOT NULL DEFAULT '',
              `attempt` INT NOT NULL DEFAULT 1,
              `error_code` VARCHAR(48) NOT NULL DEFAULT '',
              PRIMARY KEY (`id`),
              KEY `idx_tcr_thread` (`thread_id`),
              KEY `idx_tcr_run` (`run_id`, `created_at`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""";

    /** MySQL 建表顺序（运行时惰性执行，{@code CREATE TABLE IF NOT EXISTS} 幂等）。 */
    static final List<String> MYSQL_DDLS = List.of(MYSQL_THREAD_INDEX, MYSQL_PLAN_SNAPSHOTS,
            MYSQL_MESSAGE_NODES, MYSQL_TREE_POINTERS, MYSQL_OUTBOX_EVENTS,
            MYSQL_TASK_IDEMPOTENCY, MYSQL_TOOL_CALL_RECORDS);

    /**
     * 声明式迁移（对齐 Python alembic 0011 / 0012）：Java 侧没有 alembic，
     * 由 {@link MysqlCoreStore} 经 {@link SchemaMigrations} 在首次操作时
     * 按序应用并记录到 {@code core_schema_versions}。语句幂等，全新库与
     * 存量库都能安全执行。
     */
    static final String MYSQL_APPROVAL_REQUESTS = """
            CREATE TABLE IF NOT EXISTS `approval_requests` (
              `id` VARCHAR(64) NOT NULL,
              `tenant_id` VARCHAR(64) NOT NULL DEFAULT 'default',
              `user_id` VARCHAR(64) NOT NULL,
              `thread_id` VARCHAR(190) NOT NULL,
              `run_id` VARCHAR(64) NOT NULL,
              `call_id` VARCHAR(128) NOT NULL,
              `tool_name` VARCHAR(128) NOT NULL,
              `args_hash` CHAR(64) NOT NULL,
              `args_preview` TEXT NULL,
              `status` VARCHAR(16) NOT NULL,
              `expires_at` TIMESTAMP(6) NULL,
              `decided_by` VARCHAR(64) NULL,
              `decided_at` TIMESTAMP(6) NULL,
              `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
              PRIMARY KEY (`id`),
              UNIQUE KEY `uk_approval_run_call` (`run_id`, `call_id`),
              KEY `idx_approval_tenant` (`tenant_id`, `status`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;

    static final String MYSQL_AUDIT_EVENTS = """
            CREATE TABLE IF NOT EXISTS `audit_events` (
              `id` VARCHAR(64) NOT NULL,
              `tenant_id` VARCHAR(64) NOT NULL DEFAULT 'default',
              `seq` BIGINT NOT NULL,
              `actor_user_id` VARCHAR(64) NOT NULL,
              `action` VARCHAR(64) NOT NULL,
              `resource_type` VARCHAR(64) NOT NULL,
              `resource_id` VARCHAR(128) NOT NULL,
              `payload_json` JSON NOT NULL,
              `prev_hash` CHAR(64) NOT NULL,
              `hash` CHAR(64) NOT NULL,
              `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
              PRIMARY KEY (`id`),
              UNIQUE KEY `uk_audit_tenant_seq` (`tenant_id`, `seq`),
              KEY `idx_audit_tenant_time` (`tenant_id`, `created_at`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;

    static final String MYSQL_TENANT_BUDGETS = """
            CREATE TABLE IF NOT EXISTS `tenant_budgets` (
              `id` VARCHAR(64) NOT NULL,
              `tenant_id` VARCHAR(64) NOT NULL,
              `user_id` VARCHAR(64) NULL,
              `period` VARCHAR(16) NOT NULL,
              `limit_micros` BIGINT NOT NULL,
              `used_micros` BIGINT NOT NULL DEFAULT 0,
              `reserved_micros` BIGINT NOT NULL DEFAULT 0,
              `currency` VARCHAR(8) NOT NULL DEFAULT 'USD',
              `reset_at` TIMESTAMP(6) NOT NULL,
              `updated_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
              PRIMARY KEY (`id`),
              KEY `idx_budget_tenant_user` (`tenant_id`, `user_id`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;

    static final String MYSQL_BUDGET_RESERVATIONS = """
            CREATE TABLE IF NOT EXISTS `budget_reservations` (
              `id` VARCHAR(64) NOT NULL,
              `budget_id` VARCHAR(64) NOT NULL,
              `run_id` VARCHAR(64) NOT NULL,
              `call_id` VARCHAR(128) NOT NULL,
              `estimated_micros` BIGINT NOT NULL,
              `actual_micros` BIGINT NULL,
              `status` VARCHAR(16) NOT NULL,
              `expires_at` TIMESTAMP(6) NOT NULL,
              `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
              PRIMARY KEY (`id`),
              KEY `idx_budget_res_exp` (`status`, `expires_at`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;

    static final String MYSQL_WORKER_INSTANCES = """
            CREATE TABLE IF NOT EXISTS `worker_instances` (
              `instance_id` VARCHAR(96) NOT NULL,
              `role` VARCHAR(32) NOT NULL,
              `last_heartbeat_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
              `status` VARCHAR(16) NOT NULL DEFAULT 'running',
              PRIMARY KEY (`instance_id`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;

    static final List<SchemaMigrations.Migration> MYSQL_MIGRATIONS = List.of(
            new SchemaMigrations.Migration(
                    "0011_drop_cost_usage",
                    "移除遗留成本账本表（对齐 Python alembic 0011）",
                    List.of("DROP TABLE IF EXISTS `cost_usage`")),
            new SchemaMigrations.Migration(
                    "0012_middleware_tables",
                    "新增 outbox_events 与 task_idempotency（对齐 Python alembic 0012）",
                    List.of(MYSQL_OUTBOX_EVENTS, MYSQL_TASK_IDEMPOTENCY)),
            SchemaMigrations.Migration.ofSteps(
                    "0013_run_engine",
                    "新增 runs/run_events/run_steers/user_run_guards/thread_deletions 与 outbox 调度列（W1）",
                    new SchemaMigrations.SqlStep(MYSQL_RUNS),
                    new SchemaMigrations.SqlStep(MYSQL_RUN_EVENTS),
                    new SchemaMigrations.SqlStep(MYSQL_RUN_STEERS),
                    new SchemaMigrations.SqlStep(MYSQL_USER_RUN_GUARDS),
                    new SchemaMigrations.SqlStep(MYSQL_THREAD_DELETIONS),
                    new SchemaMigrations.EnsureColumn("outbox_events", "available_at",
                            "ALTER TABLE `outbox_events` ADD COLUMN `available_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)"),
                    new SchemaMigrations.EnsureColumn("outbox_events", "claimed_by",
                            "ALTER TABLE `outbox_events` ADD COLUMN `claimed_by` VARCHAR(96) NULL"),
                    new SchemaMigrations.EnsureColumn("outbox_events", "claimed_at",
                            "ALTER TABLE `outbox_events` ADD COLUMN `claimed_at` TIMESTAMP(6) NULL"),
                    new SchemaMigrations.EnsureIndex("outbox_events", "idx_outbox_available",
                            "ALTER TABLE `outbox_events` ADD KEY `idx_outbox_available` (`status`, `available_at`)")),
            SchemaMigrations.Migration.ofSteps(
                    "0014_usage_ledger",
                    "新增 usage_records（含 attempt 列，W1）",
                    new SchemaMigrations.SqlStep(MYSQL_USAGE_RECORDS),
                    new SchemaMigrations.EnsureColumn("usage_records", "attempt",
                            "ALTER TABLE `usage_records` ADD COLUMN `attempt` INT NOT NULL DEFAULT 0")),
            SchemaMigrations.Migration.ofSteps(
                    "0015_run_inputs",
                    "新增 run_inputs（W4：创建 run 的输入快照）",
                    new SchemaMigrations.SqlStep(MYSQL_RUN_INPUTS)),
            SchemaMigrations.Migration.ofSteps(
                    "0016_governance_tables",
                    "新增审批/审计/预算/worker 实例表（W7–W13）",
                    new SchemaMigrations.SqlStep(MYSQL_APPROVAL_REQUESTS),
                    new SchemaMigrations.SqlStep(MYSQL_AUDIT_EVENTS),
                    new SchemaMigrations.SqlStep(MYSQL_TENANT_BUDGETS),
                    new SchemaMigrations.SqlStep(MYSQL_BUDGET_RESERVATIONS),
                    new SchemaMigrations.SqlStep(MYSQL_WORKER_INSTANCES)),
            SchemaMigrations.Migration.ofSteps(
                    "0017_tenant_agent_runs",
                    "租户列回填与子 Agent run 字段（W7/W10）",
                    new SchemaMigrations.EnsureColumn("runs", "tenant_id",
                            "ALTER TABLE `runs` ADD COLUMN `tenant_id` VARCHAR(64) NOT NULL DEFAULT 'default'"),
                    new SchemaMigrations.EnsureColumn("runs", "parent_run_id",
                            "ALTER TABLE `runs` ADD COLUMN `parent_run_id` CHAR(36) NULL"),
                    new SchemaMigrations.EnsureColumn("runs", "root_run_id",
                            "ALTER TABLE `runs` ADD COLUMN `root_run_id` CHAR(36) NULL"),
                    new SchemaMigrations.EnsureColumn("runs", "agent_id",
                            "ALTER TABLE `runs` ADD COLUMN `agent_id` VARCHAR(64) NULL"),
                    new SchemaMigrations.EnsureColumn("thread_index", "tenant_id",
                            "ALTER TABLE `thread_index` ADD COLUMN `tenant_id` VARCHAR(64) NOT NULL DEFAULT 'default'"),
                    new SchemaMigrations.EnsureColumn("plan_snapshots", "tenant_id",
                            "ALTER TABLE `plan_snapshots` ADD COLUMN `tenant_id` VARCHAR(64) NOT NULL DEFAULT 'default'"),
                    new SchemaMigrations.EnsureColumn("message_nodes", "tenant_id",
                            "ALTER TABLE `message_nodes` ADD COLUMN `tenant_id` VARCHAR(64) NOT NULL DEFAULT 'default'"),
                    new SchemaMigrations.EnsureColumn("usage_records", "tenant_id",
                            "ALTER TABLE `usage_records` ADD COLUMN `tenant_id` VARCHAR(64) NOT NULL DEFAULT 'default'"),
                    new SchemaMigrations.EnsureIndex("runs", "idx_runs_tenant_user",
                            "ALTER TABLE `runs` ADD KEY `idx_runs_tenant_user` (`tenant_id`, `user_id`, `created_at`)"),
                    new SchemaMigrations.EnsureIndex("runs", "idx_runs_parent",
                            "ALTER TABLE `runs` ADD KEY `idx_runs_parent` (`parent_run_id`, `created_at`)")),
            SchemaMigrations.Migration.ofSteps(
                    "0018_tool_audit",
                    "工具调用审计扩展列（W11）",
                    new SchemaMigrations.EnsureColumn("tool_call_records", "tenant_id",
                            "ALTER TABLE `tool_call_records` ADD COLUMN `tenant_id` VARCHAR(64) NOT NULL DEFAULT 'default'"),
                    new SchemaMigrations.EnsureColumn("tool_call_records", "run_id",
                            "ALTER TABLE `tool_call_records` ADD COLUMN `run_id` VARCHAR(64) NOT NULL DEFAULT ''"),
                    new SchemaMigrations.EnsureColumn("tool_call_records", "policy_decision",
                            "ALTER TABLE `tool_call_records` ADD COLUMN `policy_decision` VARCHAR(32) NOT NULL DEFAULT ''"),
                    new SchemaMigrations.EnsureColumn("tool_call_records", "approval_id",
                            "ALTER TABLE `tool_call_records` ADD COLUMN `approval_id` VARCHAR(64) NOT NULL DEFAULT ''"),
                    new SchemaMigrations.EnsureColumn("tool_call_records", "sandbox_id",
                            "ALTER TABLE `tool_call_records` ADD COLUMN `sandbox_id` VARCHAR(64) NOT NULL DEFAULT ''"),
                    new SchemaMigrations.EnsureColumn("tool_call_records", "args_digest",
                            "ALTER TABLE `tool_call_records` ADD COLUMN `args_digest` CHAR(64) NOT NULL DEFAULT ''"),
                    new SchemaMigrations.EnsureColumn("tool_call_records", "result_digest",
                            "ALTER TABLE `tool_call_records` ADD COLUMN `result_digest` CHAR(64) NOT NULL DEFAULT ''"),
                    new SchemaMigrations.EnsureColumn("tool_call_records", "attempt",
                            "ALTER TABLE `tool_call_records` ADD COLUMN `attempt` INT NOT NULL DEFAULT 1"),
                    new SchemaMigrations.EnsureColumn("tool_call_records", "error_code",
                            "ALTER TABLE `tool_call_records` ADD COLUMN `error_code` VARCHAR(48) NOT NULL DEFAULT ''")));
}
