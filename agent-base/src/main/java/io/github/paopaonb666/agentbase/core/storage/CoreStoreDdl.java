package io.github.paopaonb666.agentbase.core.storage;

import java.util.List;

/**
 * 基座表 DDL（sqlite / MySQL 单一来源，对应 Python 侧 {@code ddl.py}）。
 *
 * <p>MySQL 侧逐条复制 alembic 0008（thread_index）/ 0009（plan_snapshots）；
 * sqlite 侧由 {@link SqliteCoreStore} 构造期自举。DDL 字面量与
 * {@code alembic/versions/0008_thread_index.py}、{@code 0009_plan_snapshots.py}
 * 保持逐字符一致（含反引号与 ENGINE/CHARSET 尾缀），便于对照评审。
 */
final class CoreStoreDdl {

    private CoreStoreDdl() {}

    /** thread_index 的 sqlite DDL（TIMESTAMP 仅为亲和类型，值由写入方提供）。 */
    static final String SQLITE_THREAD_INDEX = """
            CREATE TABLE IF NOT EXISTS thread_index (
              thread_id VARCHAR(190) PRIMARY KEY,
              user_id VARCHAR(64) NOT NULL,
              module VARCHAR(64) NOT NULL DEFAULT '',
              title TEXT NOT NULL DEFAULT '',
              created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
              updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
            )""";

    /** plan_snapshots 的 sqlite DDL。 */
    static final String SQLITE_PLAN_SNAPSHOTS = """
            CREATE TABLE IF NOT EXISTS plan_snapshots (
              thread_id VARCHAR(190) PRIMARY KEY,
              module VARCHAR(64) NOT NULL DEFAULT '',
              tasks_json TEXT NOT NULL DEFAULT '[]',
              cursor INTEGER NOT NULL DEFAULT 0,
              replans INTEGER NOT NULL DEFAULT 0,
              updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
            )""";

    /** message_nodes 的 sqlite DDL（逐条复制 Python ddl.py 的 _MESSAGE_NODES_SQLITE）。 */
    static final String SQLITE_MESSAGE_NODES = """
            CREATE TABLE IF NOT EXISTS message_nodes (
              node_id VARCHAR(32) PRIMARY KEY,
              seq INTEGER NOT NULL DEFAULT 0,
              thread_id VARCHAR(190) NOT NULL,
              parent_id VARCHAR(32),
              msg_id VARCHAR(64) NOT NULL DEFAULT '',
              role VARCHAR(16) NOT NULL,
              content TEXT NOT NULL DEFAULT '',
              content_json INTEGER NOT NULL DEFAULT 0,
              tool_calls_json TEXT NOT NULL DEFAULT '[]',
              tool_call_id VARCHAR(64) NOT NULL DEFAULT '',
              name VARCHAR(128) NOT NULL DEFAULT '',
              status VARCHAR(16) NOT NULL DEFAULT '',
              attachments_json TEXT NOT NULL DEFAULT '[]',
              label VARCHAR(120) NOT NULL DEFAULT '',
              starred INTEGER NOT NULL DEFAULT 0,
              archived INTEGER NOT NULL DEFAULT 0,
              created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
              deleted_at TIMESTAMP
            )""";

    /** tree_pointers 的 sqlite DDL（逐条复制 Python ddl.py 的 _TREE_POINTERS_SQLITE）。 */
    static final String SQLITE_TREE_POINTERS = """
            CREATE TABLE IF NOT EXISTS tree_pointers (
              thread_id VARCHAR(190) PRIMARY KEY,
              current_node_id VARCHAR(32) NOT NULL,
              updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
            )""";

    /** sqlite 建表自举顺序。 */
    static final List<String> SQLITE_DDLS = List.of(SQLITE_THREAD_INDEX, SQLITE_PLAN_SNAPSHOTS,
            SQLITE_MESSAGE_NODES, SQLITE_TREE_POINTERS);

    /** 属主索引：线程列表按 (user_id, module, updated_at) 走索引。 */
    static final List<String> SQLITE_INDEXES = List.of(
            "CREATE INDEX IF NOT EXISTS idx_thread_index_user"
                    + " ON thread_index (user_id, module, updated_at)");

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

    /** MySQL 建表顺序（运行时惰性执行，{@code CREATE TABLE IF NOT EXISTS} 幂等）。 */
    static final List<String> MYSQL_DDLS = List.of(MYSQL_THREAD_INDEX, MYSQL_PLAN_SNAPSHOTS,
            MYSQL_MESSAGE_NODES, MYSQL_TREE_POINTERS);
}
