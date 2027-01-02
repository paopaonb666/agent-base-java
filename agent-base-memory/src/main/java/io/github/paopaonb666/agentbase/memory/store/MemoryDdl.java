package io.github.paopaonb666.agentbase.memory.store;

import java.util.List;

/**
 * 记忆表的 DDL 单一来源（S3 收敛）：MySQL 建表与索引守卫。
 *
 * <p>MySQL 5.7 兼容约束：TEXT 不设默认值、索引用内联 KEY、显式
 * ENGINE/CHARSET（与 filestore/toollog 一致）。alembic 迁移链
 * （packages/agent-base-memory/alembic/versions/）面向已受管的生产库；
 * Java 侧运行时按本文件自举（幂等建表 + 存量表补索引守卫）。新增表/列时：
 * 先改这里，再补一条 alembic 迁移保持两边一致——不允许出现两份各自漂移
 * 的 DDL。ADR-016 起 sqlite 后端已移除。
 *
 * <p>六张表逐条对应 Python 侧 {@code agent_base_memory/store/ddl.py} 的
 * {@code _MYSQL_DDLS}（仅排版缩进因 Java 文本块而异，SQL 语句逐字一致）。
 */
public final class MemoryDdl {

    private MemoryDdl() {}

    /**
     * MySQL 侧为存量表补 #159 索引的守卫 ALTER（内联 KEY 只对新建表
     * 生效——CREATE TABLE IF NOT EXISTS 不会给已存在的表补索引；MySQL
     * 8.0 又没有 CREATE INDEX IF NOT EXISTS）。列定义与 memories 的
     * 内联 KEY 一致。
     */
    public static final String MYSQL_INDEX_MEM_USER_UPDATED =
            "ALTER TABLE memories ADD KEY idx_mem_user_updated (user_id, updated_at)";

    /**
     * MySQL 侧为存量 memory_ops 表补 #160 审计索引的守卫 ALTER（列定义与
     * 建表内联 KEY 一致；接线与 #159 同一 {@code information_schema} 守卫）。
     */
    public static final String MYSQL_INDEX_OPS_USER_CREATED =
            "ALTER TABLE memory_ops ADD KEY idx_ops_user_created (user_id, created_at)";

    /**
     * MySQL 侧关键词全文索引的守卫 ALTER（#327，Java 单边 DDL）：ngram
     * parser 需 MySQL 5.7.6+ 且 {@code ngram_token_size=2}（服务端启动
     * 变量，默认 2——与 Java CJK bigram 对齐）。parser 不可用（<5.7.6）
     * 时守卫捕获失败降级为无关键词下推，检索不受损。FULLTEXT 由引擎
     * 随 INSERT/UPDATE/DELETE 自维护，无应用层同步面。
     */
    public static final String MYSQL_FULLTEXT_MEM_CONTENT =
            "ALTER TABLE memories ADD FULLTEXT INDEX idx_mem_content_ft "
                    + "(content) WITH PARSER ngram";

    /**
     * MySQL 建表语句（与 Python _MYSQL_DDLS 逐条一致 + #159 检索索引 +
     * #160 审计索引）：LONGTEXT、内联 KEY、显式 ENGINE/CHARSET；
     * memory_ops / memory_versions 的 seq 为 AUTO_INCREMENT（同秒并列时
     * 用 seq 做稳定次序）。
     */
    public static final List<String> MYSQL_DDLS = List.of(
            """
            CREATE TABLE IF NOT EXISTS memories (
              memory_id VARCHAR(40) PRIMARY KEY,
              user_id VARCHAR(64) NOT NULL,
              agent_id VARCHAR(64) NOT NULL DEFAULT '',
              kind VARCHAR(16) NOT NULL,
              content LONGTEXT NOT NULL,
              tags_json LONGTEXT NOT NULL,
              embedding BLOB,
              embedding_dim INT NULL,
              salience DOUBLE NOT NULL DEFAULT 0.5,
              status VARCHAR(16) NOT NULL DEFAULT 'active',
              source_thread_id VARCHAR(190) NOT NULL DEFAULT '',
              source_refs_json LONGTEXT NOT NULL,
              created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
              updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
              last_accessed_at TIMESTAMP NULL,
              access_count INT NOT NULL DEFAULT 0,
              KEY idx_mem_scope (user_id, status),
              KEY idx_mem_agent (user_id, agent_id),
              KEY idx_mem_user_updated (user_id, updated_at)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """,
            """
            CREATE TABLE IF NOT EXISTS memory_blocks (
              user_id VARCHAR(64) NOT NULL,
              agent_id VARCHAR(64) NOT NULL,
              label VARCHAR(64) NOT NULL,
              content LONGTEXT NOT NULL,
              char_limit INT NOT NULL DEFAULT 2000,
              version INT NOT NULL DEFAULT 0,
              updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
              PRIMARY KEY (user_id, agent_id, label)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """,
            """
            CREATE TABLE IF NOT EXISTS session_summaries (
              user_id VARCHAR(64) NOT NULL,
              thread_id VARCHAR(190) NOT NULL,
              summary LONGTEXT NOT NULL,
              agent_id VARCHAR(64) NOT NULL DEFAULT '',
              covered_message_count INT NOT NULL DEFAULT 0,
              updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
              PRIMARY KEY (user_id, thread_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """,
            """
            CREATE TABLE IF NOT EXISTS doc_chunks (
              chunk_id VARCHAR(40) PRIMARY KEY,
              file_id VARCHAR(32) NOT NULL,
              thread_id VARCHAR(190) NOT NULL DEFAULT '',
              user_id VARCHAR(64) NOT NULL,
              agent_id VARCHAR(64) NOT NULL DEFAULT '',
              ordinal INT NOT NULL DEFAULT 0,
              text LONGTEXT NOT NULL,
              offsets_json LONGTEXT,
              embedding BLOB,
              embedding_dim INT NULL,
              created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
              KEY idx_chunks_user (user_id),
              KEY idx_chunks_file (file_id),
              KEY idx_chunks_thread (thread_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """,
            """
            CREATE TABLE IF NOT EXISTS memory_ops (
              op_id VARCHAR(40) NOT NULL,
              seq BIGINT NOT NULL AUTO_INCREMENT,
              op VARCHAR(32) NOT NULL,
              user_id VARCHAR(64) NOT NULL DEFAULT '',
              agent_id VARCHAR(64) NOT NULL DEFAULT '',
              thread_id VARCHAR(190) NOT NULL DEFAULT '',
              detail_json LONGTEXT NOT NULL,
              status VARCHAR(16) NOT NULL DEFAULT 'ok',
              error_text LONGTEXT,
              duration_ms INT NOT NULL DEFAULT 0,
              created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
              PRIMARY KEY (op_id),
              KEY idx_ops_seq (seq),
              -- #160：审计主路径 WHERE user_id=? … ORDER BY created_at DESC。
              KEY idx_ops_user_created (user_id, created_at)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """,
            """
            CREATE TABLE IF NOT EXISTS memory_versions (
              version_id VARCHAR(40) NOT NULL,
              seq BIGINT NOT NULL AUTO_INCREMENT,
              memory_id VARCHAR(40) NOT NULL,
              user_id VARCHAR(64) NOT NULL,
              op VARCHAR(16) NOT NULL,
              content LONGTEXT NOT NULL,
              previous_content LONGTEXT,
              status VARCHAR(16) NOT NULL DEFAULT 'active',
              created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
              PRIMARY KEY (version_id),
              -- MySQL 要求 AUTO_INCREMENT 列自身带索引；复合索引里 seq 不是首列不算。
              KEY idx_versions_seq (seq),
              KEY idx_versions_memory (memory_id, seq)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """,
            """
            CREATE TABLE IF NOT EXISTS memory_pipeline_jobs (
              job_id VARCHAR(40) PRIMARY KEY,
              tenant_id VARCHAR(64) NOT NULL DEFAULT 'default',
              user_id VARCHAR(64) NOT NULL DEFAULT '',
              agent_id VARCHAR(64) NOT NULL DEFAULT '',
              thread_id VARCHAR(190) NOT NULL DEFAULT '',
              turn_key VARCHAR(190) NOT NULL DEFAULT '',
              op VARCHAR(32) NOT NULL,
              payload_json LONGTEXT NOT NULL,
              status VARCHAR(16) NOT NULL DEFAULT 'pending',
              attempts INT NOT NULL DEFAULT 0,
              last_error LONGTEXT,
              created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
              updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
              KEY idx_jobs_pending (status, created_at),
              KEY idx_jobs_idem (tenant_id, user_id, thread_id, turn_key, op)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """);

    /** 迁移标识（对齐 Python alembic 0017）：memory_pipeline_jobs 持久化任务表。 */
    public static final String MIGRATION_PIPELINE_JOBS = "memory_0017_pipeline_jobs";
}
