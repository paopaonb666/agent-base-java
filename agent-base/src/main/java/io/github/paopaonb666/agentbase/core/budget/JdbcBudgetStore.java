package io.github.paopaonb666.agentbase.core.budget;

import io.github.paopaonb666.agentbase.core.storage.MysqlSchema;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;

/** MySQL 预算存储：tenant_budgets 单行（id=tenant:user），reserve 原子校验上限。 */
public final class JdbcBudgetStore implements BudgetStore {

    private final DataSource dataSource;
    private volatile boolean ready;

    public JdbcBudgetStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    private Connection open() throws SQLException {
        Connection conn = dataSource.getConnection();
        if (!ready) {
            MysqlSchema.ensure(conn);
            ready = true;
        }
        return conn;
    }

    private static String id(String tenantId, String userId) {
        return (tenantId == null ? "default" : tenantId) + ":" + (userId == null ? "" : userId);
    }

    @Override
    public Optional<Usage> current(String tenantId, String userId, Instant now) {
        try (Connection conn = open();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT used_micros, reserved_micros, limit_micros FROM tenant_budgets WHERE id = ?")) {
            ps.setString(1, id(tenantId, userId));
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new Usage(rs.getLong(1), rs.getLong(2), rs.getLong(3)));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("jdbc budget store: current failed", e);
        }
    }

    @Override
    public boolean reserve(String tenantId, String userId, long micros, long limitMicros) {
        String key = id(tenantId, userId);
        try (Connection conn = open()) {
            boolean auto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                long limit = limitMicros;
                long used = 0;
                long reserved = 0;
                boolean exists = false;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT used_micros, reserved_micros, limit_micros FROM tenant_budgets WHERE id = ? FOR UPDATE")) {
                    ps.setString(1, key);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            exists = true;
                            used = rs.getLong(1);
                            reserved = rs.getLong(2);
                            limit = rs.getLong(3);
                        }
                    }
                }
                if (limitMicros >= 0) {
                    limit = limitMicros;
                }
                if (limit > 0 && used + reserved + micros > limit) {
                    conn.rollback();
                    return false;
                }
                if (!exists) {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO tenant_budgets (id, tenant_id, user_id, period, limit_micros, used_micros, reserved_micros, currency, reset_at, updated_at) VALUES (?,?,?,?,?,0,?,?,?,?)")) {
                        ps.setString(1, key);
                        ps.setString(2, tenantId == null ? "default" : tenantId);
                        ps.setString(3, userId);
                        ps.setString(4, "total");
                        ps.setLong(5, limit);
                        ps.setLong(6, micros);
                        ps.setString(7, "USD");
                        ps.setTimestamp(8, Timestamp.from(Instant.now().plusSeconds(3650L * 86400)));
                        ps.setTimestamp(9, Timestamp.from(Instant.now()));
                        ps.executeUpdate();
                    }
                } else {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE tenant_budgets SET limit_micros = ?, reserved_micros = reserved_micros + ?, updated_at = ? WHERE id = ?")) {
                        ps.setLong(1, limit);
                        ps.setLong(2, micros);
                        ps.setTimestamp(3, Timestamp.from(Instant.now()));
                        ps.setString(4, key);
                        ps.executeUpdate();
                    }
                }
                conn.commit();
                return true;
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(auto);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("jdbc budget store: reserve failed", e);
        }
    }

    @Override
    public void settle(String tenantId, String userId, long reservedMicros, long actualMicros) {
        try (Connection conn = open();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE tenant_budgets SET reserved_micros = GREATEST(0, reserved_micros - ?), used_micros = used_micros + ?, updated_at = ? WHERE id = ?")) {
            ps.setLong(1, reservedMicros);
            ps.setLong(2, actualMicros);
            ps.setTimestamp(3, Timestamp.from(Instant.now()));
            ps.setString(4, id(tenantId, userId));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("jdbc budget store: settle failed", e);
        }
    }

    @Override
    public void release(String tenantId, String userId, long reservedMicros) {
        try (Connection conn = open();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE tenant_budgets SET reserved_micros = GREATEST(0, reserved_micros - ?), updated_at = ? WHERE id = ?")) {
            ps.setLong(1, reservedMicros);
            ps.setTimestamp(2, Timestamp.from(Instant.now()));
            ps.setString(3, id(tenantId, userId));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("jdbc budget store: release failed", e);
        }
    }

    @Override
    public void putLimit(String tenantId, String userId, long limitMicros) {
        String key = id(tenantId, userId);
        try (Connection conn = open();
             PreparedStatement ps = conn.prepareStatement(
                     "INSERT INTO tenant_budgets (id, tenant_id, user_id, period, limit_micros, used_micros, reserved_micros, currency, reset_at, updated_at) VALUES (?,?,?,?,?,0,0,?,?,?) " +
                             "ON DUPLICATE KEY UPDATE limit_micros = VALUES(limit_micros), updated_at = VALUES(updated_at)")) {
            ps.setString(1, key);
            ps.setString(2, tenantId == null ? "default" : tenantId);
            ps.setString(3, userId);
            ps.setString(4, "total");
            ps.setLong(5, limitMicros);
            ps.setString(6, "USD");
            ps.setTimestamp(7, Timestamp.from(Instant.now().plusSeconds(3650L * 86400)));
            ps.setTimestamp(8, Timestamp.from(Instant.now()));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("jdbc budget store: putLimit failed", e);
        }
    }
}
