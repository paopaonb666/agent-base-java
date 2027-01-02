package io.github.paopaonb666.agentbase.core.audit;

import io.github.paopaonb666.agentbase.core.storage.MysqlSchema;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** MySQL 审计存储：哈希链与内存实现同语义，按租户串行追加。 */
public final class JdbcAuditStore implements AuditStore {

    private final DataSource dataSource;
    private volatile boolean ready;

    public JdbcAuditStore(DataSource dataSource) {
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

    @Override
    public synchronized AuditEvent append(String tenantId, String actorUserId, String action,
                                          String resourceType, String resourceId, String payloadJson) {
        String tenant = tenantId == null || tenantId.isBlank() ? "default" : tenantId;
        String actor = actorUserId == null ? "system" : actorUserId;
        String resource = resourceId == null ? "" : resourceId;
        String payload = payloadJson == null ? "{}" : payloadJson;
        try (Connection conn = open()) {
            AuditEvent last = last(conn, tenant);
            long seq = last == null ? 1 : last.seq() + 1;
            String prev = last == null ? "GENESIS" : last.hash();
            String id = "aud_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
            Instant now = Instant.now();
            String hash = InMemoryAuditStore.hash(prev, tenant, seq, actor, action,
                    resourceType, resource, payload);
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO audit_events (id, tenant_id, seq, actor_user_id, action, resource_type, resource_id, payload_json, prev_hash, hash, created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?)")) {
                ps.setString(1, id);
                ps.setString(2, tenant);
                ps.setLong(3, seq);
                ps.setString(4, actor);
                ps.setString(5, action);
                ps.setString(6, resourceType == null ? "" : resourceType);
                ps.setString(7, resource);
                ps.setString(8, payload);
                ps.setString(9, prev);
                ps.setString(10, hash);
                ps.setTimestamp(11, Timestamp.from(now));
                ps.executeUpdate();
            }
            return new AuditEvent(id, tenant, seq, actor, action,
                    resourceType == null ? "" : resourceType, resource, payload, prev, hash, now);
        } catch (SQLException e) {
            throw new IllegalStateException("jdbc audit store: append failed", e);
        }
    }

    private AuditEvent last(Connection conn, String tenant) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, tenant_id, seq, actor_user_id, action, resource_type, resource_id, payload_json, prev_hash, hash, created_at FROM audit_events WHERE tenant_id = ? ORDER BY seq DESC LIMIT 1")) {
            ps.setString(1, tenant);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? map(rs) : null;
            }
        }
    }

    @Override
    public List<AuditEvent> list(String tenantId, int limit) {
        String tenant = tenantId == null ? "default" : tenantId;
        List<AuditEvent> all = listAll(tenant);
        int from = Math.max(0, all.size() - Math.max(1, limit));
        return List.copyOf(all.subList(from, all.size()));
    }

    @Override
    public List<AuditEvent> listAll(String tenantId) {
        String tenant = tenantId == null ? "default" : tenantId;
        try (Connection conn = open();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT id, tenant_id, seq, actor_user_id, action, resource_type, resource_id, payload_json, prev_hash, hash, created_at FROM audit_events WHERE tenant_id = ? ORDER BY seq ASC")) {
            ps.setString(1, tenant);
            List<AuditEvent> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(map(rs));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("jdbc audit store: list failed", e);
        }
    }

    @Override
    public long nextSeq(String tenantId) {
        AuditEvent last = last(tenantId);
        return last == null ? 1 : last.seq() + 1;
    }

    @Override
    public AuditEvent last(String tenantId) {
        String tenant = tenantId == null ? "default" : tenantId;
        try (Connection conn = open()) {
            return last(conn, tenant);
        } catch (SQLException e) {
            throw new IllegalStateException("jdbc audit store: last failed", e);
        }
    }

    private static AuditEvent map(ResultSet rs) throws SQLException {
        Timestamp ts = rs.getTimestamp("created_at");
        return new AuditEvent(rs.getString("id"), rs.getString("tenant_id"), rs.getLong("seq"),
                rs.getString("actor_user_id"), rs.getString("action"),
                rs.getString("resource_type"), rs.getString("resource_id"),
                rs.getString("payload_json"), rs.getString("prev_hash"), rs.getString("hash"),
                ts == null ? Instant.now() : ts.toInstant());
    }
}
