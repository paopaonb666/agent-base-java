package io.github.paopaonb666.agentbase.core.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.github.paopaonb666.agentbase.core.storage.SchemaMigrations.EnsureColumn;
import io.github.paopaonb666.agentbase.core.storage.SchemaMigrations.EnsureIndex;
import io.github.paopaonb666.agentbase.core.storage.SchemaMigrations.Migration;
import io.github.paopaonb666.agentbase.core.storage.SchemaMigrations.SqlStep;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * P0-3 动作 B：真 MySQL schema 迁移破坏性演练（一次性数据库
 * {@code agent_base_drill_mig}，不触碰生产库 {@code agent_base}）。
 *
 * <p>覆盖：核心迁移全量应用与只读预检、校验和漂移 fail-fast 与恢复后重跑、
 * 自定义迁移失败不记版本且无半成品表、版本表备份/恢复后重试只补未应用迁移
 * （已应用迁移不重复执行）。所有断言只记录计数/标记/错误摘要，不写真实数据。
 * 设置 {@code DRILL_MIGRATION_EVIDENCE_OUT} 时输出脱敏 JSON 证据。
 */
class MysqlMigrationDrillIntegrationTest {

    private static final Logger LOG = LoggerFactory.getLogger(MysqlMigrationDrillIntegrationTest.class);
    private static final String HOST = env("CHECKPOINTER_MYSQL_HOST", "127.0.0.1");
    private static final int PORT = Integer.parseInt(env("CHECKPOINTER_MYSQL_PORT", "3306"));
    private static final String USER = env("CHECKPOINTER_MYSQL_USER", "root");
    private static final String PASSWORD = env("CHECKPOINTER_MYSQL_PASSWORD", "agent_test_pw");
    private static final String DATABASE = env("DRILL_MIGRATION_DATABASE", "agent_base_drill_mig");
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isEmpty() ? fallback : value;
    }

    private static String serverUrl() {
        return "jdbc:mysql://" + HOST + ":" + PORT
                + "/?useUnicode=true&characterEncoding=utf8&allowPublicKeyRetrieval=true&useSSL=false";
    }

    private static String dbUrl() {
        return MySqlPools.jdbcUrl(HOST, PORT, DATABASE);
    }

    private static boolean available() {
        try (Connection conn = DriverManager.getConnection(serverUrl(), USER, PASSWORD)) {
            return conn.isValid(3);
        } catch (SQLException e) {
            return false;
        }
    }

    private static void assumeMysql() {
        if (available()) {
            return;
        }
        String message = "MySQL 8 不可用（" + HOST + ":" + PORT + "/" + DATABASE
                + "）；真 MySQL schema 迁移演练需要可用的 MySQL 8 服务";
        if ("true".equalsIgnoreCase(System.getenv("REQUIRE_MYSQL_IT"))
                || "true".equalsIgnoreCase(System.getenv("CI"))) {
            fail(message);
        }
        Assumptions.assumeTrue(false, message);
    }

    private static void prepareDatabase() throws SQLException {
        try (Connection server = DriverManager.getConnection(serverUrl(), USER, PASSWORD);
             Statement st = server.createStatement()) {
            st.execute("CREATE DATABASE IF NOT EXISTS `" + DATABASE
                    + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        }
        try (Connection conn = DriverManager.getConnection(dbUrl(), USER, PASSWORD)) {
            dropAllTables(conn);
        }
    }

    private static void dropAllTables(Connection conn) throws SQLException {
        List<String> tables = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SHOW TABLES")) {
            while (rs.next()) {
                tables.add(rs.getString(1));
            }
        }
        if (tables.isEmpty()) {
            return;
        }
        try (Statement st = conn.createStatement()) {
            st.execute("SET FOREIGN_KEY_CHECKS=0");
            try {
                for (String table : tables) {
                    st.execute("DROP TABLE IF EXISTS `" + table.replace("`", "``") + "`");
                }
            } finally {
                st.execute("SET FOREIGN_KEY_CHECKS=1");
            }
        }
    }

    private static boolean tableExists(Connection conn, String table) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getLong(1) > 0;
            }
        }
    }

    private static boolean columnExists(Connection conn, String table, String column) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getLong(1) > 0;
            }
        }
    }

    private static boolean indexExists(Connection conn, String table, String index) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND INDEX_NAME = ?")) {
            ps.setString(1, table);
            ps.setString(2, index);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getLong(1) > 0;
            }
        }
    }

    private static long count(Connection conn, String table) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM `" + table + "`")) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    private static String queryString(Connection conn, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static void execute(Connection conn, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            ps.executeUpdate();
        }
    }

    private static List<String> tableNames(Connection conn) throws SQLException {
        List<String> names = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SHOW TABLES")) {
            while (rs.next()) {
                names.add(rs.getString(1));
            }
        }
        return names;
    }

    private static void writeEvidence(Map<String, Object> evidence) {
        String out = System.getenv("DRILL_MIGRATION_EVIDENCE_OUT");
        if (out == null || out.isBlank()) {
            return;
        }
        try {
            Path path = Path.of(out);
            if (path.getParent() != null) {
                Files.createDirectories(path.getParent());
            }
            Files.writeString(path, MAPPER.writeValueAsString(evidence) + "\n", StandardCharsets.UTF_8);
        } catch (Exception e) {
            LOG.warn("drill evidence write failed: {}", e.getMessage());
        }
    }

    @Test
    void coreMigrationsAndCustomFailureRetryWithBackupRestore() throws Exception {
        assumeMysql();
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("drill", "mysql-schema-migration");
        evidence.put("database", DATABASE);
        evidence.put("started_at", Instant.now().toString());
        evidence.put("status", "failed");
        try {
            prepareDatabase();
            try (Connection conn = DriverManager.getConnection(dbUrl(), USER, PASSWORD)) {
                runCoreDrill(conn, evidence);
                runCustomMigrationDrill(conn, evidence);
            }
            evidence.put("status", "passed");
        } catch (Throwable error) {
            evidence.put("error", String.valueOf(error.getMessage()));
            throw error;
        } finally {
            evidence.put("finished_at", Instant.now().toString());
            writeEvidence(evidence);
            try (Connection conn = DriverManager.getConnection(dbUrl(), USER, PASSWORD)) {
                dropAllTables(conn);
            } catch (SQLException cleanupError) {
                LOG.warn("drill cleanup failed: {}", cleanupError.getMessage());
            }
        }
    }

    private void runCoreDrill(Connection conn, Map<String, Object> evidence) throws SQLException {
        int expected = CoreStoreDdl.MYSQL_MIGRATIONS.size();
        assertTrue(expected > 0, "core migration list must not be empty");
        List<String> expectedIds = CoreStoreDdl.MYSQL_MIGRATIONS.stream().map(Migration::id).toList();

        MysqlSchema.ensure(conn);

        List<String> pending = MysqlSchema.pendingCoreMigrations(conn);
        List<String> applied = MysqlSchema.appliedCoreMigrations(conn);
        List<String> missing = MysqlSchema.missingCoreTables(conn);
        List<String> tables = tableNames(conn);

        assertTrue(pending.isEmpty(), "pending core migrations after ensure: " + pending);
        assertTrue(missing.isEmpty(), "missing core tables after ensure: " + missing);
        assertTrue(applied.containsAll(expectedIds), "applied core migrations missing ids: " + applied);
        assertEquals(expected, applied.size(), "applied core migration count");

        Map<String, Object> core = new LinkedHashMap<>();
        core.put("expected_count", expected);
        core.put("expected_ids", expectedIds);
        core.put("applied_ids", applied);
        core.put("pending_after_ensure", pending);
        core.put("missing_tables_after_ensure", missing);
        core.put("tables_after_ensure", tables);

        // 幂等重跑：不产生新迁移、不破坏既有版本记录
        MysqlSchema.ensure(conn);
        List<String> appliedAgain = MysqlSchema.appliedCoreMigrations(conn);
        assertEquals(applied.size(), appliedAgain.size(), "ensure rerun must be idempotent");
        core.put("rerun_idempotent", true);

        // 校验和漂移：篡改已应用迁移的 checksum，ensure 必须 fail-fast
        Migration first = CoreStoreDdl.MYSQL_MIGRATIONS.get(0);
        String driftId = first.id();
        String originalChecksum = queryString(conn,
                "SELECT checksum FROM core_schema_versions WHERE id = ?", driftId);
        assertNotNull(originalChecksum, "checksum must be recorded for " + driftId);
        assertEquals(first.checksum(), originalChecksum, "recorded checksum matches definition");
        execute(conn, "UPDATE core_schema_versions SET checksum = ? WHERE id = ?",
                "drifted-" + "0".repeat(16), driftId);
        IllegalStateException driftError = assertThrows(IllegalStateException.class,
                () -> MysqlSchema.ensure(conn));
        String driftMessage = String.valueOf(driftError.getMessage());
        assertTrue(driftMessage.contains("checksum mismatch"), "drift error: " + driftMessage);
        assertTrue(driftMessage.contains(driftId), "drift error must name migration id: " + driftMessage);
        core.put("checksum_drift_detected", true);
        core.put("checksum_drift_id", driftId);
        core.put("checksum_drift_error", driftMessage);
        assertEquals(applied, MysqlSchema.appliedCoreMigrations(conn),
                "drift failure must not record new versions");
        assertTrue(MysqlSchema.missingCoreTables(conn).isEmpty(),
                "drift failure must not drop core tables");

        // 恢复备份的原 checksum 后重跑成功
        execute(conn, "UPDATE core_schema_versions SET checksum = ? WHERE id = ?",
                originalChecksum, driftId);
        MysqlSchema.ensure(conn);
        assertEquals(originalChecksum, queryString(conn,
                "SELECT checksum FROM core_schema_versions WHERE id = ?", driftId),
                "checksum restored");
        assertTrue(MysqlSchema.pendingCoreMigrations(conn).isEmpty(),
                "pending core migrations after restore rerun");
        core.put("checksum_restore_ok", true);
        core.put("rerun_after_restore_ok", true);
        evidence.put("core", core);
    }

    private void runCustomMigrationDrill(Connection conn, Map<String, Object> evidence) throws SQLException {
        Migration createA = new Migration("9001_drill_create_a", "create drill_a with seed row",
                List.of("CREATE TABLE drill_a (id INT PRIMARY KEY, note VARCHAR(64) NOT NULL)",
                        "INSERT INTO drill_a (id, note) VALUES (1, 'seed-a')"));
        Migration brokenB = new Migration("9002_drill_add_b", "broken migration (syntax error)",
                List.of("CREATE TABLE drill_broken ("));
        Migration fixedB = Migration.ofSteps("9002_drill_add_b", "add drill_b and drill_a.extra",
                new SqlStep("CREATE TABLE IF NOT EXISTS drill_b (id INT PRIMARY KEY)"),
                new EnsureColumn("drill_a", "extra", "ALTER TABLE drill_a ADD COLUMN extra VARCHAR(16) NULL"),
                new EnsureIndex("drill_a", "idx_drill_a_note", "CREATE INDEX idx_drill_a_note ON drill_a (note)"));

        Map<String, Object> custom = new LinkedHashMap<>();
        custom.put("component", "drill");
        custom.put("versions_table", "drill_schema_versions");
        custom.put("migration_ids", List.of(createA.id(), brokenB.id()));

        MysqlMigrationExecutor executor = new MysqlMigrationExecutor(conn);

        // 第 1 次：A 成功、B 失败 → fail-fast，只记录 A，无半成品表
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> SchemaMigrations.apply("drill", executor, List.of(createA, brokenB), LOG));
        String failureMessage = String.valueOf(failure.getMessage());
        assertTrue(failureMessage.contains("9002_drill_add_b"),
                "failure error must name failed migration: " + failureMessage);
        assertTrue(failureMessage.contains("drill_schema_versions"),
                "failure error must point to versions table: " + failureMessage);

        List<String> versionsAfterFailure = executor.appliedVersions("drill_schema_versions");
        assertTrue(versionsAfterFailure.contains(createA.id()),
                "successful migration A must be recorded: " + versionsAfterFailure);
        assertFalse(versionsAfterFailure.contains(brokenB.id()),
                "failed migration B must not be recorded: " + versionsAfterFailure);
        assertEquals(1, versionsAfterFailure.size(), "only A recorded after failure");
        assertFalse(tableExists(conn, "drill_broken"), "failed CREATE must not leave partial table");
        assertTrue(tableExists(conn, "drill_a"), "drill_a must exist after A");
        assertEquals(1L, count(conn, "drill_a"), "seed row from A must exist once");
        assertFalse(columnExists(conn, "drill_a", "extra"), "failed migration must not add columns");

        custom.put("failure_detected", true);
        custom.put("failure_error", failureMessage);
        custom.put("versions_after_failure", versionsAfterFailure);
        custom.put("failed_id_recorded", false);
        custom.put("partial_table_exists_after_failure", false);
        custom.put("a_rows_after_failure", 1L);

        // 备份版本表，模拟运维误删版本表后从备份恢复
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE drill_versions_backup AS SELECT * FROM drill_schema_versions");
        }
        execute(conn, "DELETE FROM drill_schema_versions");
        assertTrue(executor.appliedVersions("drill_schema_versions").isEmpty(),
                "versions cleared to simulate corruption");
        execute(conn, "INSERT INTO drill_schema_versions (id, checksum, applied_at) "
                + "SELECT id, checksum, applied_at FROM drill_versions_backup");
        List<String> versionsAfterRestore = executor.appliedVersions("drill_schema_versions");
        assertEquals(List.of(createA.id()), versionsAfterRestore, "versions restored from backup");
        custom.put("backup_restored", true);
        custom.put("versions_after_restore", versionsAfterRestore);

        // 修复 B 后重跑：只补 B，A 不重复执行（drill_a 种子行仍 1 行）
        SchemaMigrations.apply("drill", executor, List.of(createA, fixedB), LOG);
        List<String> versionsAfterRetry = executor.appliedVersions("drill_schema_versions");
        assertTrue(versionsAfterRetry.contains(createA.id()), "A still recorded after retry");
        assertTrue(versionsAfterRetry.contains(fixedB.id()), "B recorded after retry");
        assertEquals(2, versionsAfterRetry.size(), "exactly A and B recorded after retry");
        assertEquals(1L, count(conn, "drill_a"), "A must not re-execute on retry (seed row stays 1)");
        assertTrue(tableExists(conn, "drill_b"), "drill_b created by fixed B");
        assertTrue(columnExists(conn, "drill_a", "extra"), "EnsureColumn added drill_a.extra");
        assertTrue(indexExists(conn, "drill_a", "idx_drill_a_note"), "EnsureIndex created idx_drill_a_note");

        // 再重跑一次：条件 DDL 幂等、无重复记录
        SchemaMigrations.apply("drill", executor, List.of(createA, fixedB), LOG);
        assertEquals(2, executor.appliedVersions("drill_schema_versions").size(),
                "second retry must not add versions");
        assertEquals(1L, count(conn, "drill_a"), "seed row still single after idempotent rerun");

        custom.put("retry_ok", true);
        custom.put("versions_after_retry", versionsAfterRetry);
        custom.put("a_rows_after_retry", 1L);
        custom.put("b_table_exists", true);
        custom.put("b_column_exists", true);
        custom.put("b_index_exists", true);
        custom.put("idempotent_rerun_ok", true);
        evidence.put("custom", custom);
    }
}
