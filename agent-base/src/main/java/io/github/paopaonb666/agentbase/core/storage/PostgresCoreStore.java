package io.github.paopaonb666.agentbase.core.storage;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Postgres 基座存储参考实现（W13）：覆盖 thread_index / plan_snapshots 两张核心表，
 * 用于验证 SQL 方言抽象与迁移路径；生产默认仍为 MySQL。
 */
public final class PostgresCoreStore extends AbstractSqlCoreStore {

    private final String url;
    private final String user;
    private final String password;
    private final SqlDialect dialect = PostgresDialect.INSTANCE;
    private volatile boolean ready;

    public PostgresCoreStore(String url, String user, String password) {
        this.url = Objects.requireNonNull(url, "url");
        this.user = Objects.requireNonNull(user, "user");
        this.password = password == null ? "" : password;
    }

    private Connection open() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }

    private void ensureTables(Connection conn) throws SQLException {
        if (ready) {
            return;
        }
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS thread_index ("
                    + "thread_id VARCHAR(190) PRIMARY KEY, user_id VARCHAR(64) NOT NULL, "
                    + "tenant_id VARCHAR(64) NOT NULL DEFAULT 'default', module VARCHAR(64) NOT NULL DEFAULT '', "
                    + "title TEXT NOT NULL, created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, "
                    + "updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_thread_index_user ON thread_index (user_id, module, updated_at)");
            st.execute("CREATE TABLE IF NOT EXISTS plan_snapshots ("
                    + "thread_id VARCHAR(190) PRIMARY KEY, tenant_id VARCHAR(64) NOT NULL DEFAULT 'default', "
                    + "module VARCHAR(64) NOT NULL DEFAULT '', tasks_json TEXT NOT NULL, "
                    + "cursor BIGINT NOT NULL DEFAULT 0, replans BIGINT NOT NULL DEFAULT 0, "
                    + "updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP)");
        }
        ready = true;
    }

    @Override
    protected int execute(String sql, Object... params) {
        try (Connection conn = open()) {
            ensureTables(conn);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                bind(ps, params);
                return ps.executeUpdate();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("postgres core store: execute failed", e);
        }
    }

    @Override
    protected List<Object[]> fetchAll(String sql, Object... params) {
        try (Connection conn = open()) {
            ensureTables(conn);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                bind(ps, params);
                try (ResultSet rs = ps.executeQuery()) {
                    int columns = rs.getMetaData().getColumnCount();
                    List<Object[]> rows = new ArrayList<>();
                    while (rs.next()) {
                        Object[] row = new Object[columns];
                        for (int i = 0; i < columns; i++) {
                            row[i] = rs.getObject(i + 1);
                        }
                        rows.add(row);
                    }
                    return rows;
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("postgres core store: query failed", e);
        }
    }

    @Override
    protected Object toSqlTs(double epochSeconds) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli((long) (epochSeconds * 1000)),
                ZoneOffset.UTC);
    }

    @Override
    protected double fromSqlTs(Object value) {
        if (value instanceof java.sql.Timestamp ts) {
            return ts.toInstant().toEpochMilli() / 1000.0;
        }
        if (value instanceof LocalDateTime ldt) {
            return ldt.toInstant(ZoneOffset.UTC).toEpochMilli() / 1000.0;
        }
        return System.currentTimeMillis() / 1000.0;
    }

    public SqlDialect dialect() {
        return dialect;
    }

    @Override
    public void close() {
        // 参考实现每操作短连接，无需释放连接池。
    }
}
