package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.storage.MySqlPools;
import io.github.paopaonb666.agentbase.core.storage.MysqlSchema;
import org.junit.jupiter.api.Assumptions;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * 真 MySQL 8 集成测试基建（W1）：连接参数与 CI {@code java} job 的 services
 * 环境变量对齐（{@code CHECKPOINTER_MYSQL_*}，默认 127.0.0.1:3306 root /
 * agent_test_pw / agent_base_test）。本机/CI 不可用时 skip；若 CI 环境
 * （{@code CI=true}）或 {@code REQUIRE_MYSQL_IT=true} 下不可用则直接失败，
 * 防止门禁静默跳过。
 */
final class MysqlTestSupport {

    static final String HOST = env("CHECKPOINTER_MYSQL_HOST", "127.0.0.1");
    static final int PORT = Integer.parseInt(env("CHECKPOINTER_MYSQL_PORT", "3306"));
    static final String USER = env("CHECKPOINTER_MYSQL_USER", "root");
    static final String PASSWORD = env("CHECKPOINTER_MYSQL_PASSWORD", "agent_test_pw");
    static final String DATABASE = env("CHECKPOINTER_MYSQL_DATABASE", "agent_base_test");

    private static final List<String> TABLES = List.of(
            "runs", "run_events", "run_steers", "usage_records", "user_run_guards",
            "thread_deletions", "outbox_events", "task_idempotency", "thread_index",
            "plan_snapshots", "message_nodes", "tree_pointers", "ab_thread_states",
            "core_schema_versions");

    private MysqlTestSupport() {
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isEmpty() ? fallback : value;
    }

    static String jdbcUrl() {
        return MySqlPools.jdbcUrl(HOST, PORT, DATABASE);
    }

    static Connection connect() throws SQLException {
        return DriverManager.getConnection(jdbcUrl() + "&connectTimeout=5000&socketTimeout=30000",
                USER, PASSWORD);
    }

    static Settings settings() {
        return Settings.load(Map.of(
                "ENV", "development",
                "CHECKPOINTER_BACKEND", "mysql",
                "CHECKPOINTER_MYSQL_HOST", HOST,
                "CHECKPOINTER_MYSQL_PORT", String.valueOf(PORT),
                "CHECKPOINTER_MYSQL_USER", USER,
                "CHECKPOINTER_MYSQL_PASSWORD", PASSWORD,
                "CHECKPOINTER_MYSQL_DATABASE", DATABASE), null);
    }

    static boolean available() {
        try (Connection conn = connect()) {
            return conn.isValid(3);
        } catch (SQLException e) {
            return false;
        }
    }

    static void assumeAvailable() {
        if (available()) {
            return;
        }
        String message = "MySQL 8 不可用（" + HOST + ":" + PORT + "/" + DATABASE
                + "）；W1 真 MySQL 集成测试需要 MySQL 8.0 服务（CI java job services）";
        if ("true".equalsIgnoreCase(System.getenv("CI"))
                || "true".equalsIgnoreCase(System.getenv("REQUIRE_MYSQL_IT"))) {
            fail(message);
        }
        Assumptions.assumeTrue(false, message);
    }

    static void dropAll() throws SQLException {
        try (Connection conn = connect(); Statement st = conn.createStatement()) {
            for (String table : TABLES) {
                st.execute("DROP TABLE IF EXISTS `" + table + "`");
            }
        }
    }

    static void ensureSchema() throws SQLException {
        try (Connection conn = connect()) {
            MysqlSchema.ensure(conn);
        }
    }

    /** 预置 thread_index 行（入口层在 createRun 前已认领线程）。 */
    static void seedThreadIndex(Connection conn, String threadId, String userId, String module)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT IGNORE INTO thread_index (thread_id, user_id, module, title, created_at, updated_at)"
                        + " VALUES (?, ?, ?, '', NOW(6), NOW(6))")) {
            ps.setString(1, threadId);
            ps.setString(2, userId);
            ps.setString(3, module);
            ps.executeUpdate();
        }
    }

    static void seedThreadIndex(String threadId, String userId, String module) throws SQLException {
        try (Connection conn = connect()) {
            seedThreadIndex(conn, threadId, userId, module);
        }
    }

    static long queryLong(String sql, Object... params) throws SQLException {
        try (Connection conn = connect();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    static boolean tableExists(String table) throws SQLException {
        try (Connection conn = connect();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM information_schema.TABLES"
                             + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?")) {
            ps.setString(1, table);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getLong(1) > 0;
            }
        }
    }
}
