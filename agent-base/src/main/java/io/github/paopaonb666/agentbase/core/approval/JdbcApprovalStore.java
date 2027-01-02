package io.github.paopaonb666.agentbase.core.approval;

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
import java.util.Optional;

/** MySQL 审批存储，表结构见 CoreStoreDdl.MYSQL_APPROVAL_REQUESTS。 */
public final class JdbcApprovalStore implements ApprovalStore {

    private final DataSource dataSource;
    private volatile boolean ready;

    public JdbcApprovalStore(DataSource dataSource) {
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
    public ApprovalRequest save(ApprovalRequest request) {
        try (Connection conn = open();
             PreparedStatement ps = conn.prepareStatement(
                     "INSERT INTO approval_requests (id, tenant_id, user_id, thread_id, run_id, call_id, tool_name, args_hash, args_preview, status, expires_at, decided_by, decided_at, created_at) " +
                             "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE status=VALUES(status), expires_at=VALUES(expires_at), decided_by=VALUES(decided_by), decided_at=VALUES(decided_at)")) {
            ps.setString(1, request.id());
            ps.setString(2, request.tenantId());
            ps.setString(3, request.userId());
            ps.setString(4, request.threadId() == null ? "" : request.threadId());
            ps.setString(5, request.runId());
            ps.setString(6, request.callId());
            ps.setString(7, request.toolName());
            ps.setString(8, request.argsHash());
            ps.setString(9, request.argsPreview());
            ps.setString(10, request.status().name());
            ps.setTimestamp(11, request.expiresAt() == null ? null : Timestamp.from(request.expiresAt()));
            ps.setString(12, request.decidedBy());
            ps.setTimestamp(13, request.decidedAt() == null ? null : Timestamp.from(request.decidedAt()));
            ps.setTimestamp(14, Timestamp.from(request.createdAt() == null ? Instant.now() : request.createdAt()));
            ps.executeUpdate();
            return request;
        } catch (SQLException e) {
            throw new IllegalStateException("jdbc approval store: save failed", e);
        }
    }

    @Override
    public Optional<ApprovalRequest> find(String id) {
        try (Connection conn = open();
             PreparedStatement ps = conn.prepareStatement("SELECT * FROM approval_requests WHERE id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("jdbc approval store: find failed", e);
        }
    }

    @Override
    public Optional<ApprovalRequest> findByRunCall(String runId, String callId) {
        try (Connection conn = open();
             PreparedStatement ps = conn.prepareStatement("SELECT * FROM approval_requests WHERE run_id = ? AND call_id = ?")) {
            ps.setString(1, runId);
            ps.setString(2, callId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("jdbc approval store: findByRunCall failed", e);
        }
    }

    @Override
    public List<ApprovalRequest> listByRun(String runId) {
        return query("SELECT * FROM approval_requests WHERE run_id = ? ORDER BY created_at ASC", runId);
    }

    @Override
    public List<ApprovalRequest> listPending() {
        return query("SELECT * FROM approval_requests WHERE status = 'PENDING' ORDER BY created_at ASC");
    }

    private List<ApprovalRequest> query(String sql, Object... params) {
        try (Connection conn = open();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            List<ApprovalRequest> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(map(rs));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("jdbc approval store: query failed", e);
        }
    }

    private static ApprovalRequest map(ResultSet rs) throws SQLException {
        return new ApprovalRequest(rs.getString("id"), rs.getString("tenant_id"),
                rs.getString("user_id"), rs.getString("thread_id"), rs.getString("run_id"),
                rs.getString("call_id"), rs.getString("tool_name"), rs.getString("args_hash"),
                rs.getString("args_preview"), ApprovalStatus.valueOf(rs.getString("status")),
                instant(rs.getTimestamp("expires_at")), rs.getString("decided_by"),
                instant(rs.getTimestamp("decided_at")), instant(rs.getTimestamp("created_at")));
    }

    private static Instant instant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
