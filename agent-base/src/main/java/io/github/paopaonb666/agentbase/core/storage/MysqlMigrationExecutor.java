package io.github.paopaonb666.agentbase.core.storage;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * MySQL 方言的迁移执行通道（W1）：{@code GET_LOCK} 互斥 + 版本表 +
 * {@code information_schema} 条件 DDL 元数据查询。连接由调用方持有并保证
 * 同一条连接完成整轮迁移（{@code GET_LOCK} 是连接级锁）。
 */
public final class MysqlMigrationExecutor implements SchemaMigrations.Executor {

    private final Connection conn;

    public MysqlMigrationExecutor(Connection conn) {
        this.conn = conn;
    }

    @Override
    public void ensureVersionsTable(String table) throws SQLException {
        String safeTable = requireIdentifier(table);
        try (Statement st = conn.createStatement()) {
            // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- safeTable 已由 requireIdentifier 白名单校验
            st.execute("CREATE TABLE IF NOT EXISTS `" + safeTable + "` ("
                    + "`id` VARCHAR(128) NOT NULL, "
                    + "`checksum` VARCHAR(64) NULL, "
                    + "`applied_at` TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, "
                    + "PRIMARY KEY (`id`)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
        }
        if (!columnExists(safeTable, "checksum")) {
            try (Statement st = conn.createStatement()) {
                // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- safeTable 已由 requireIdentifier 白名单校验
                st.execute("ALTER TABLE `" + safeTable + "` ADD COLUMN `checksum` VARCHAR(64) NULL");
            }
        }
    }

    @Override
    public void recordVersion(String table, String id) throws SQLException {
        recordVersion(table, id, null);
    }

    @Override
    public void recordVersion(String table, String id, String checksum) throws SQLException {
        String safeTable = requireIdentifier(table);
        // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- safeTable 已由 requireIdentifier 白名单校验
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT IGNORE INTO `" + safeTable + "` (`id`, `checksum`) VALUES (?, ?)")) {
            ps.setString(1, id);
            ps.setString(2, checksum);
            // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- safeTable 已由 requireIdentifier 白名单校验
            ps.executeUpdate();
        }
    }

    @Override
    public java.util.Map<String, String> appliedChecksums(String table) throws SQLException {
        String safeTable = requireIdentifier(table);
        java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
        try (Statement st = conn.createStatement();
             // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- safeTable 已由 requireIdentifier 白名单校验
             ResultSet rs = st.executeQuery("SELECT `id`, `checksum` FROM `" + safeTable + "`")) {
            while (rs.next()) {
                out.put(rs.getString(1), rs.getString(2));
            }
        } catch (SQLException e) {
            return out;
        }
        return out;
    }

    @Override
    public List<String> appliedVersions(String table) throws SQLException {
        String safeTable = requireIdentifier(table);
        List<String> ids = new ArrayList<>();
        try (Statement st = conn.createStatement();
             // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- safeTable 已由 requireIdentifier 白名单校验
             ResultSet rs = st.executeQuery("SELECT `id` FROM `" + safeTable + "`")) {
            while (rs.next()) {
                ids.add(rs.getString(1));
            }
        } catch (SQLException e) {
            return ids;
        }
        return ids;
    }

    private static String requireIdentifier(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_]+")) {
            throw new IllegalArgumentException("非法 schema 标识符: " + value);
        }
        return value;
    }

    @Override
    public void execute(String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    @Override
    public boolean tryAcquireLock(String lockName, int timeoutSeconds) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT GET_LOCK(?, ?)")) {
            ps.setString(1, lockName);
            ps.setInt(2, timeoutSeconds);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) == 1;
            }
        }
    }

    @Override
    public void releaseLock(String lockName) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT RELEASE_LOCK(?)")) {
            ps.setString(1, lockName);
            ps.executeQuery().close();
        }
    }

    @Override
    public boolean columnExists(String table, String column) throws SQLException {
        return metadataExists("SELECT COUNT(*) FROM information_schema.COLUMNS"
                + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?",
                table, column);
    }

    @Override
    public boolean indexExists(String table, String index) throws SQLException {
        return metadataExists("SELECT COUNT(*) FROM information_schema.STATISTICS"
                + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND INDEX_NAME = ?",
                table, index);
    }

    private boolean metadataExists(String sql, String first, String second) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, first);
            ps.setString(2, second);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getLong(1) > 0;
            }
        }
    }
}
