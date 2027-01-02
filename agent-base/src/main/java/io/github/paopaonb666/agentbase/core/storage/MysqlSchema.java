package io.github.paopaonb666.agentbase.core.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * MySQL 基座 schema 自举（W1）：先执行 {@link CoreStoreDdl#MYSQL_DDLS}
 * 的 {@code CREATE TABLE IF NOT EXISTS}，再按序应用
 * {@link CoreStoreDdl#MYSQL_MIGRATIONS}（0011–0014，含 0013/0014 Run 存储
 * 内核与 {@code GET_LOCK} 并发迁移）。{@link MysqlCoreStore} 与
 * {@link io.github.paopaonb666.agentbase.core.run.MysqlRunStore} 共用此入口。
 */
public final class MysqlSchema {

    private static final Logger LOG = LoggerFactory.getLogger(MysqlSchema.class);

    private MysqlSchema() {
    }

    /** 只读预检：返回尚未应用的 core 迁移 id（不执行 DDL）。 */
    public static java.util.List<String> pendingCoreMigrations(Connection conn) {
        return SchemaMigrations.pendingIds(new MysqlMigrationExecutor(conn),
                CoreStoreDdl.MYSQL_MIGRATIONS);
    }

    /** 已应用的 core 迁移 id 列表。 */
    public static java.util.List<String> appliedCoreMigrations(Connection conn) throws SQLException {
        return new MysqlMigrationExecutor(conn).appliedVersions("core_schema_versions");
    }

    /** 校验基座核心表是否齐全（verify-schema 用）；返回缺失表名列表。 */
    public static java.util.List<String> missingCoreTables(Connection conn) throws SQLException {
        java.util.List<String> required = java.util.List.of(
                "thread_index", "plan_snapshots", "message_nodes", "runs", "run_inputs",
                "run_events", "usage_records", "outbox_events", "tool_call_records",
                "approval_requests", "audit_events", "tenant_budgets");
        java.util.List<String> missing = new java.util.ArrayList<>();
        for (String table : required) {
            try (java.sql.PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?")) {
                ps.setString(1, table);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    if (!rs.next() || rs.getLong(1) == 0) {
                        missing.add(table);
                    }
                }
            }
        }
        return missing;
    }

    /** 在给定连接上幂等自举基座表与迁移（连接由调用方持有）。 */
    public static void ensure(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            for (String ddl : CoreStoreDdl.MYSQL_DDLS) {
                st.execute(ddl);
            }
        }
        SchemaMigrations.apply("core", new MysqlMigrationExecutor(conn),
                CoreStoreDdl.MYSQL_MIGRATIONS, LOG);
    }
}
