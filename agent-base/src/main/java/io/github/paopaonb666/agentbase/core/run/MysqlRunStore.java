package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.storage.MySqlPools;
import io.github.paopaonb666.agentbase.core.storage.MysqlSchema;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.StringJoiner;
import java.util.function.Function;

/**
 * MySQL 8 RunStore（W1）：每事务一条池化连接（{@link MySqlPools}），
 * 首次使用经 {@link MysqlSchema#ensure(Connection)} 自举表与迁移（0011–0014）。
 *
 * <p>事务语义：显式 {@code autoCommit=false}，work 成功 commit、运行时异常
 * rollback；整事务对 MySQL 1213/1205（死锁/锁等待）最多重试 3 次。所有时间
 * 列由数据库 {@code NOW(6)} 生成（{@link MysqlTx#now()} 读库时钟）。
 */
public final class MysqlRunStore implements RunStore {

    private static final int MAX_TX_ATTEMPTS = 3;
    private static final long RETRY_BASE_DELAY_MILLIS = 50L;

    private static final String RUN_COLUMNS = "run_id, user_id, module, graph_module, thread_id,"
            + " kind, mode, profile, status, attempt, outcome, lease_owner, lease_epoch,"
            + " lease_expires_at, heartbeat_at, resume_of, consumed_by_run_id, turn_node_id,"
            + " cancel_requested_at, error_code, error_message, prompt_tokens, completion_tokens,"
            + " llm_calls, last_seq, finalized_at, created_at, started_at, ended_at, updated_at,"
            + " dispatch_seq, busy_retries, queued_at, events_pruned_before_seq,"
            + " finalizer_claim_token, finalizer_claimed_at, tenant_id, parent_run_id,"
            + " root_run_id, agent_id";

    private static final String OCCUPYING_STATUSES =
            "('queued','running','paused','interrupted')";

    private final String url;
    private final String user;
    private final String password;
    private volatile boolean schemaReady;

    public MysqlRunStore(Settings.CheckpointerSettings s) {
        this(MySqlPools.jdbcUrl(s.mysqlHost, s.mysqlPort, s.mysqlDatabase),
                s.mysqlUser, s.mysqlPassword.value());
    }

    public MysqlRunStore(String url, String user, String password) {
        this.url = Objects.requireNonNull(url, "url");
        this.user = Objects.requireNonNull(user, "user");
        this.password = password == null ? "" : password;
    }

    private Connection open() throws SQLException {
        return MySqlPools.pool(url, user, password).getConnection();
    }

    private void ensureSchema(Connection conn) throws SQLException {
        if (schemaReady) {
            return;
        }
        MysqlSchema.ensure(conn);
        schemaReady = true;
    }

    @Override
    public void heartbeatWorker(String instanceId, String role) {
        try (Connection conn = open()) {
            ensureSchema(conn);
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO worker_instances (instance_id, role, last_heartbeat_at, status) VALUES (?, ?, NOW(6), 'running') "
                            + "ON DUPLICATE KEY UPDATE role = VALUES(role), last_heartbeat_at = NOW(6), status = 'running'")) {
                ps.setString(1, instanceId);
                ps.setString(2, role == null ? "worker" : role);
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("mysql run store: heartbeatWorker failed", e);
        }
    }

    @Override
    public void markWorkerStopped(String instanceId) {
        try (Connection conn = open()) {
            ensureSchema(conn);
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE worker_instances SET status = 'stopped', last_heartbeat_at = NOW(6) WHERE instance_id = ?")) {
                ps.setString(1, instanceId);
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("mysql run store: markWorkerStopped failed", e);
        }
    }

    @Override
    public int markStaleWorkersStopped(int staleSeconds) {
        try (Connection conn = open()) {
            ensureSchema(conn);
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE worker_instances SET status = 'stopped' "
                            + "WHERE status = 'running' AND last_heartbeat_at < DATE_SUB(NOW(6), INTERVAL ? SECOND)")) {
                ps.setInt(1, Math.max(0, staleSeconds));
                return ps.executeUpdate();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("mysql run store: markStaleWorkersStopped failed", e);
        }
    }

    @Override
    public List<Map<String, Object>> listWorkers() {
        try (Connection conn = open()) {
            ensureSchema(conn);
            List<Map<String, Object>> out = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT instance_id, role, last_heartbeat_at, status FROM worker_instances ORDER BY instance_id");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("instance_id", rs.getString(1));
                    row.put("role", rs.getString(2));
                    Timestamp ts = rs.getTimestamp(3);
                    row.put("last_heartbeat_at", ts == null ? null : ts.toInstant().toString());
                    row.put("status", rs.getString(4));
                    out.add(row);
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("mysql run store: listWorkers failed", e);
        }
    }

    @Override
    public <T> T inTransaction(Function<RunTx, T> work) {
        RuntimeException last = null;
        for (int attempt = 1; attempt <= MAX_TX_ATTEMPTS; attempt++) {
            try (Connection conn = open()) {
                ensureSchema(conn);
                conn.setAutoCommit(false);
                try {
                    T result = work.apply(new MysqlTx(conn));
                    conn.commit();
                    return result;
                } catch (RuntimeException e) {
                    rollbackQuietly(conn);
                    if (attempt < MAX_TX_ATTEMPTS && MySqlPools.isRetryableMysqlError(e, true)) {
                        last = e;
                        sleepBackoff(attempt);
                        continue;
                    }
                    throw e;
                } finally {
                    restoreAutoCommitQuietly(conn);
                }
            } catch (SQLException e) {
                RuntimeException wrapped = new IllegalStateException(
                        "mysql run store: 连接/事务失败", e);
                if (attempt < MAX_TX_ATTEMPTS && MySqlPools.isRetryableMysqlError(e, true)) {
                    last = wrapped;
                    sleepBackoff(attempt);
                    continue;
                }
                throw wrapped;
            }
        }
        throw last == null ? new IllegalStateException("mysql run store: 事务重试耗尽") : last;
    }

    private static void rollbackQuietly(Connection conn) {
        try {
            conn.rollback();
        } catch (SQLException ignored) {
            // 连接已断开时回滚失败可忽略（服务端自动回滚）。
        }
    }

    private static void restoreAutoCommitQuietly(Connection conn) {
        try {
            conn.setAutoCommit(true);
        } catch (SQLException ignored) {
            // 归还池前连接即将关闭/重置；忽略。
        }
    }

    private static void sleepBackoff(int attempt) {
        try {
            Thread.sleep(RETRY_BASE_DELAY_MILLIS * (1L << (attempt - 1)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ── 只读查询（事务包装，保证 schema 自举与重试语义） ──────────────

    @Override
    public Optional<RunRecord> findRun(String runId) {
        return inTransaction(tx -> Optional.ofNullable(tx.findRun(runId)));
    }

    @Override
    public List<RunRecord> listRunsByThread(String threadId) {
        return inTransaction(tx -> {
            Connection conn = tx.connection();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT " + RUN_COLUMNS + " FROM runs WHERE thread_id = ?"
                            + " ORDER BY created_at ASC, run_id ASC")) {
                ps.setString(1, threadId);
                return readRuns(ps);
            } catch (SQLException e) {
                throw sqlFailure("listRunsByThread", e);
            }
        });
    }

    @Override
    public List<RunRecord> listOccupyingRunsByThread(String threadId) {
        return inTransaction(tx -> tx.listOccupyingRunsByThread(threadId));
    }

    @Override
    public long countOccupyingRunsByUser(String userId) {
        return inTransaction(tx -> (long) tx.listOccupyingRunsByUser(userId).size());
    }

    @Override
    public List<RunRecord> listRunsByParent(String parentRunId) {
        if (parentRunId == null || parentRunId.isEmpty()) {
            return List.of();
        }
        return MySqlPools.runWithRetry(false, () -> {
            try (Connection conn = open()) {
                ensureSchema(conn);
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT " + RUN_COLUMNS + " FROM runs WHERE parent_run_id = ?"
                                + " ORDER BY created_at, run_id")) {
                    ps.setString(1, parentRunId);
                    return readRuns(ps);
                }
            } catch (SQLException e) {
                throw sqlFailure("listRunsByParent", e);
            }
        });
    }

    @Override
    public Optional<RunRecord> findRunByResumeOf(String resumeOf) {
        if (resumeOf == null) {
            return Optional.empty();
        }
        return inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "SELECT " + RUN_COLUMNS + " FROM runs WHERE resume_of = ? LIMIT 1")) {
                ps.setString(1, resumeOf);
                List<RunRecord> rows = readRuns(ps);
                return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
            } catch (SQLException e) {
                throw sqlFailure("findRunByResumeOf", e);
            }
        });
    }

    @Override
    public void insertUsageRecords(List<UsageRecordDraft> records) {
        if (records == null || records.isEmpty()) {
            return;
        }
        inTransaction(tx -> {
            tx.insertUsageRecords(records);
            return null;
        });
    }

    @Override
    public Optional<RunInput> findRunInput(String runId) {
        return inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "SELECT run_id, message, attachments_json, parent_node_id, regenerate"
                            + " FROM run_inputs WHERE run_id = ?")) {
                ps.setString(1, runId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(new RunInput(rs.getString(1), rs.getString(2),
                            parseAttachments(rs.getString(3)), rs.getString(4), rs.getBoolean(5)));
                }
            } catch (SQLException e) {
                throw sqlFailure("findRunInput", e);
            }
        });
    }

    @Override
    public List<RunEventRecord> listEvents(String runId, long afterSeq, int limit) {
        return inTransaction(tx -> {
            int max = limit <= 0 ? Integer.MAX_VALUE : limit;
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "SELECT run_id, seq, attempt, event_type, event_json, created_at"
                            + " FROM run_events WHERE run_id = ? AND seq > ?"
                            + " ORDER BY seq ASC LIMIT ?")) {
                ps.setString(1, runId);
                ps.setLong(2, afterSeq);
                ps.setInt(3, max);
                List<RunEventRecord> out = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(new RunEventRecord(rs.getString(1), rs.getLong(2), rs.getInt(3),
                                rs.getString(4), rs.getString(5), instant(rs, 6)));
                    }
                }
                return out;
            } catch (SQLException e) {
                throw sqlFailure("listEvents", e);
            }
        });
    }

    @Override
    public List<RunSteer> listPendingSteers(String runId, int limit) {
        return inTransaction(tx -> {
            int max = limit <= 0 ? Integer.MAX_VALUE : limit;
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "SELECT id, run_id, user_id, kind, content, consumed_at, created_at"
                            + " FROM run_steers WHERE run_id = ? AND consumed_at IS NULL"
                            + " ORDER BY id ASC LIMIT ?")) {
                ps.setString(1, runId);
                ps.setInt(2, max);
                return readSteers(ps);
            } catch (SQLException e) {
                throw sqlFailure("listPendingSteers", e);
            }
        });
    }

    @Override
    public List<RunOutboxEvent> listOutboxEvents() {
        return inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "SELECT event_id, event_type, payload_json, status, attempts, created_at,"
                            + " available_at, published_at, claimed_by, claimed_at"
                            + " FROM outbox_events ORDER BY created_at ASC, event_id ASC")) {
                List<RunOutboxEvent> out = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(new RunOutboxEvent(rs.getString(1), rs.getString(2),
                                rs.getString(3), rs.getString(4), rs.getInt(5),
                                instant(rs, 6), instant(rs, 7), instant(rs, 8),
                                rs.getString(9), instant(rs, 10)));
                    }
                }
                return out;
            } catch (SQLException e) {
                throw sqlFailure("listOutboxEvents", e);
            }
        });
    }

    @Override
    public List<RunOutboxEvent> claimOutboxBatch(String instance, int limit) {
        return inTransaction(tx -> {
            Connection conn = tx.connection();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT event_id, event_type, payload_json, status, attempts, created_at,"
                            + " available_at, published_at, claimed_by, claimed_at"
                            + " FROM outbox_events WHERE status = 'pending'"
                            + " AND available_at <= NOW(6)"
                            + " ORDER BY created_at ASC, event_id ASC LIMIT ?"
                            + " FOR UPDATE SKIP LOCKED")) {
                ps.setInt(1, Math.max(1, limit));
                List<RunOutboxEvent> claimed = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        claimed.add(new RunOutboxEvent(rs.getString(1), rs.getString(2),
                                rs.getString(3), rs.getString(4), rs.getInt(5),
                                instant(rs, 6), instant(rs, 7), instant(rs, 8),
                                rs.getString(9), instant(rs, 10)));
                    }
                }
                if (claimed.isEmpty()) {
                    return claimed;
                }
                Instant now = tx.now();
                List<RunOutboxEvent> out = new ArrayList<>(claimed.size());
                for (RunOutboxEvent e : claimed) {
                    try (PreparedStatement up = conn.prepareStatement(
                            "UPDATE outbox_events SET status = 'inflight', claimed_by = ?,"
                                    + " claimed_at = NOW(6) WHERE event_id = ?"
                                    + " AND status = 'pending'")) {
                        up.setString(1, instance);
                        up.setString(2, e.eventId());
                        up.executeUpdate();
                    }
                    out.add(new RunOutboxEvent(e.eventId(), e.eventType(), e.payloadJson(),
                            "inflight", e.attempts(), e.createdAt(), e.availableAt(),
                            e.publishedAt(), instance, now));
                }
                return out;
            } catch (SQLException e) {
                throw sqlFailure("claimOutboxBatch", e);
            }
        });
    }

    @Override
    public int resetStaleOutboxInflight(int staleSeconds) {
        return inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "UPDATE outbox_events SET status = 'pending', claimed_by = NULL,"
                            + " claimed_at = NULL WHERE status = 'inflight'"
                            + " AND claimed_at < DATE_SUB(NOW(6), INTERVAL ? SECOND)")) {
                ps.setInt(1, Math.max(1, staleSeconds));
                return ps.executeUpdate();
            } catch (SQLException e) {
                throw sqlFailure("resetStaleOutboxInflight", e);
            }
        });
    }

    @Override
    public boolean markOutboxPublished(String eventId, String instance) {
        return inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "UPDATE outbox_events SET status = 'published', published_at = NOW(6)"
                            + " WHERE event_id = ? AND status = 'inflight' AND claimed_by = ?")) {
                ps.setString(1, eventId);
                ps.setString(2, instance);
                return ps.executeUpdate() > 0;
            } catch (SQLException e) {
                throw sqlFailure("markOutboxPublished", e);
            }
        });
    }

    @Override
    public int markOutboxFailure(String eventId, String instance) {
        return inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "UPDATE outbox_events SET"
                            + " status = CASE WHEN attempts + 1 >= 20 THEN 'dead' ELSE 'pending' END,"
                            + " available_at = CASE WHEN attempts + 1 >= 20 THEN available_at"
                            + " ELSE DATE_ADD(NOW(6), INTERVAL LEAST(60, POW(2, LEAST(attempts + 1, 6))) SECOND) END,"
                            + " attempts = attempts + 1, claimed_by = NULL, claimed_at = NULL"
                            + " WHERE event_id = ? AND status = 'inflight' AND claimed_by = ?")) {
                ps.setString(1, eventId);
                ps.setString(2, instance);
                return ps.executeUpdate();
            } catch (SQLException e) {
                throw sqlFailure("markOutboxFailure", e);
            }
        });
    }

    @Override
    public OutboxStats outboxStats() {
        return inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "SELECT COALESCE(SUM(status = 'pending'), 0),"
                            + " COALESCE(SUM(status = 'dead'), 0),"
                            + " COALESCE(SUM(status = 'inflight'), 0),"
                            + " COALESCE(GREATEST(0, TIMESTAMPDIFF(SECOND,"
                            + "   MIN(CASE WHEN status = 'pending' THEN created_at END), NOW(6))), 0)"
                            + " FROM outbox_events")) {
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return new OutboxStats(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4));
                }
            } catch (SQLException e) {
                throw sqlFailure("outboxStats", e);
            }
        });
    }

    @Override
    public List<String> findExpiredLeaseRunIds(int limit) {
        return inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "SELECT run_id FROM runs WHERE status = 'running'"
                            + " AND lease_expires_at IS NOT NULL AND lease_expires_at <= NOW(6)"
                            + " ORDER BY lease_expires_at ASC LIMIT ?")) {
                ps.setInt(1, Math.max(1, limit));
                return readIds(ps);
            } catch (SQLException e) {
                throw sqlFailure("findExpiredLeaseRunIds", e);
            }
        });
    }

    @Override
    public List<String> findStaleQueuedRunIds(int staleSeconds, int limit) {
        return inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "SELECT run_id FROM runs WHERE status = 'queued'"
                            + " AND COALESCE(queued_at, created_at) < DATE_SUB(NOW(6), INTERVAL ? SECOND)"
                            + " ORDER BY COALESCE(queued_at, created_at) ASC LIMIT ?")) {
                ps.setInt(1, Math.max(1, staleSeconds));
                ps.setInt(2, Math.max(1, limit));
                return readIds(ps);
            } catch (SQLException e) {
                throw sqlFailure("findStaleQueuedRunIds", e);
            }
        });
    }

    @Override
    public List<String> findStaleInterruptedRunIds(int ttlSeconds, int limit) {
        return inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "SELECT run_id FROM runs WHERE status = 'interrupted'"
                            + " AND updated_at < DATE_SUB(NOW(6), INTERVAL ? SECOND)"
                            + " ORDER BY updated_at ASC LIMIT ?")) {
                ps.setInt(1, Math.max(1, ttlSeconds));
                ps.setInt(2, Math.max(1, limit));
                return readIds(ps);
            } catch (SQLException e) {
                throw sqlFailure("findStaleInterruptedRunIds", e);
            }
        });
    }

    private static List<String> readIds(PreparedStatement ps) throws SQLException {
        List<String> ids = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ids.add(rs.getString(1));
            }
        }
        return ids;
    }

    @Override
    public RetentionResult purgeExpiredRuns(int runRetentionDays, int eventsRetentionDays,
                                            int batchSize) {
        int max = Math.max(1, batchSize);
        return inTransaction(tx -> {
            Connection conn = tx.connection();
            int runs = 0;
            int events = 0;
            int steers = 0;
            try {
                List<String> ids = new ArrayList<>();
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT run_id FROM runs WHERE status IN ('succeeded','failed','cancelled','resumed')"
                                + " AND ended_at IS NOT NULL"
                                + " AND ended_at < DATE_SUB(NOW(6), INTERVAL ? DAY)"
                                + " ORDER BY ended_at ASC LIMIT ?")) {
                    ps.setInt(1, Math.max(1, runRetentionDays));
                    ps.setInt(2, max);
                    ids = readIds(ps);
                }
                if (!ids.isEmpty()) {
                    String in = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
                    events += deleteByIds(conn, "DELETE FROM run_events WHERE run_id IN (" + in + ")", ids);
                    steers += deleteByIds(conn, "DELETE FROM run_steers WHERE run_id IN (" + in + ")", ids);
                    deleteByIds(conn, "DELETE FROM run_inputs WHERE run_id IN (" + in + ")", ids);
                    runs = deleteByIds(conn, "DELETE FROM runs WHERE run_id IN (" + in + ")", ids);
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "DELETE FROM run_events WHERE created_at < DATE_SUB(NOW(6), INTERVAL ? DAY)"
                                + " AND NOT EXISTS (SELECT 1 FROM runs r WHERE r.run_id = run_events.run_id)"
                                + " LIMIT ?")) {
                    ps.setInt(1, Math.max(1, eventsRetentionDays));
                    ps.setInt(2, max);
                    events += ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "DELETE FROM run_steers WHERE consumed_at IS NOT NULL"
                                + " AND consumed_at < DATE_SUB(NOW(6), INTERVAL 7 DAY) LIMIT ?")) {
                    ps.setInt(1, max);
                    steers += ps.executeUpdate();
                }
            } catch (SQLException e) {
                throw sqlFailure("purgeExpiredRuns", e);
            }
            return new RetentionResult(runs, events, steers);
        });
    }

    private static int deleteByIds(Connection conn, String sql, List<String> ids) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < ids.size(); i++) {
                ps.setString(i + 1, ids.get(i));
            }
            return ps.executeUpdate();
        }
    }

    @Override
    public List<String> findUnfinalizedRunIds(int limit) {
        return inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "SELECT run_id FROM runs WHERE ended_at IS NOT NULL AND finalized_at IS NULL"
                            + " AND ended_at < DATE_SUB(NOW(6), INTERVAL 1 MINUTE)"
                            + " ORDER BY ended_at ASC LIMIT ?")) {
                ps.setInt(1, Math.max(1, limit));
                return readIds(ps);
            } catch (SQLException e) {
                throw sqlFailure("findUnfinalizedRunIds", e);
            }
        });
    }

    @Override
    public EngineStats engineStats() {
        return inTransaction(tx -> {
            Connection conn = tx.connection();
            Map<RunStatus, Long> active = new LinkedHashMap<>();
            try {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT status, COUNT(*) FROM runs WHERE status IN"
                                + " ('queued','running','paused','interrupted') GROUP BY status")) {
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            active.put(RunStatus.fromWire(rs.getString(1)), rs.getLong(2));
                        }
                    }
                }
                long oldestQueued = 0;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT COALESCE(GREATEST(0, TIMESTAMPDIFF(SECOND,"
                                + " MIN(COALESCE(queued_at, created_at)), NOW(6))), 0)"
                                + " FROM runs WHERE status = 'queued'")) {
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            oldestQueued = rs.getLong(1);
                        }
                    }
                }
                long inflight = 0;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT COUNT(*) FROM runs WHERE status = 'running'")) {
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            inflight = rs.getLong(1);
                        }
                    }
                }
                return new EngineStats(active, oldestQueued, inflight);
            } catch (SQLException e) {
                throw sqlFailure("engineStats", e);
            }
        });
    }

    @Override
    public List<RunRecord> listRunsByUser(String userId, String threadId, String status,
                                          String beforeRunId, int limit) {
        return inTransaction(tx -> {
            Connection conn = tx.connection();
            int max = Math.max(1, Math.min(limit <= 0 ? 20 : limit, 100));
            Instant beforeCreated = null;
            String beforeId = null;
            if (beforeRunId != null && !beforeRunId.isEmpty()) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT created_at FROM runs WHERE run_id = ? AND user_id = ?")) {
                    ps.setString(1, beforeRunId);
                    ps.setString(2, userId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            return List.of();
                        }
                        beforeCreated = instant(rs, 1);
                        beforeId = beforeRunId;
                    }
                } catch (SQLException e) {
                    throw sqlFailure("listRunsByUser.cursor", e);
                }
            }
            StringBuilder sql = new StringBuilder("SELECT " + RUN_COLUMNS
                    + " FROM runs WHERE user_id = ?");
            List<Object> params = new ArrayList<>();
            params.add(userId);
            if (threadId != null && !threadId.isEmpty()) {
                sql.append(" AND thread_id = ?");
                params.add(threadId);
            }
            if (status != null && !status.isEmpty()) {
                sql.append(" AND status = ?");
                params.add(status);
            }
            if (beforeCreated != null) {
                sql.append(" AND (created_at < ? OR (created_at = ? AND run_id < ?))");
                params.add(Timestamp.from(beforeCreated));
                params.add(Timestamp.from(beforeCreated));
                params.add(beforeId);
            }
            sql.append(" ORDER BY created_at DESC, run_id DESC LIMIT ?");
            params.add(max);
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                for (int i = 0; i < params.size(); i++) {
                    ps.setObject(i + 1, params.get(i));
                }
                return readRuns(ps);
            } catch (SQLException e) {
                throw sqlFailure("listRunsByUser", e);
            }
        });
    }

    @Override
    public boolean isThreadDeleted(String threadId) {
        return inTransaction(tx -> tx.isThreadDeleted(threadId));
    }

    @Override
    public boolean heartbeat(RunLease lease, int leaseSeconds) {
        return inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "UPDATE runs SET lease_expires_at = DATE_ADD(NOW(6), INTERVAL ? SECOND),"
                            + " heartbeat_at = NOW(6), updated_at = NOW(6)"
                            + " WHERE run_id = ? AND lease_owner = ? AND lease_epoch = ?"
                            + " AND status = 'running'")) {
                ps.setInt(1, Math.max(1, leaseSeconds));
                ps.setString(2, lease.runId());
                ps.setString(3, lease.owner());
                ps.setLong(4, lease.epoch());
                return ps.executeUpdate() == 1;
            } catch (SQLException e) {
                throw sqlFailure("heartbeat", e);
            }
        });
    }

    @Override
    public boolean isLeaseHeld(RunLease lease) {
        return inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "SELECT 1 FROM runs WHERE run_id = ? AND lease_owner = ? AND lease_epoch = ?"
                            + " AND status = 'running' AND lease_expires_at > NOW(6) LIMIT 1")) {
                ps.setString(1, lease.runId());
                ps.setString(2, lease.owner());
                ps.setLong(3, lease.epoch());
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            } catch (SQLException e) {
                throw sqlFailure("isLeaseHeld", e);
            }
        });
    }

    @Override
    public List<UsageRecord> listUsageByRun(String runId) {
        return inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "SELECT id, run_id, user_id, module, thread_id, source, profile, model,"
                            + " prompt_tokens, completion_tokens, total_tokens, duration_ms, ok,"
                            + " fallback_index, error_kind, attempt, created_at"
                            + " FROM usage_records WHERE run_id = ? ORDER BY id ASC")) {
                ps.setString(1, runId);
                return readUsage(ps);
            } catch (SQLException e) {
                throw sqlFailure("listUsageByRun", e);
            }
        });
    }

    @Override
    public List<UsageRecord> listUsageByUser(String userId, int limit) {
        int max = limit <= 0 ? Integer.MAX_VALUE : limit;
        return inTransaction(tx -> {
            try (PreparedStatement ps = tx.connection().prepareStatement(
                    "SELECT id, run_id, user_id, module, thread_id, source, profile, model,"
                            + " prompt_tokens, completion_tokens, total_tokens, duration_ms, ok,"
                            + " fallback_index, error_kind, attempt, created_at"
                            + " FROM usage_records WHERE user_id = ?"
                            + " ORDER BY created_at ASC, id ASC LIMIT ?")) {
                ps.setString(1, userId);
                ps.setInt(2, max);
                return readUsage(ps);
            } catch (SQLException e) {
                throw sqlFailure("listUsageByUser", e);
            }
        });
    }

    private static List<UsageRecord> readUsage(PreparedStatement ps) throws SQLException {
        List<UsageRecord> out = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new UsageRecord(
                        rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8),
                        rs.getInt(9), rs.getInt(10), rs.getInt(11), rs.getInt(12),
                        rs.getBoolean(13), rs.getInt(14), rs.getString(15), rs.getInt(16),
                        instant(rs, 17)));
            }
        }
        return out;
    }

    @Override
    public void close() {
        // 共享池由 MySqlPools 进程退出钩子关闭；单实例无独占资源。
    }

    // ── 行映射/绑定小工具 ─────────────────────────────────────────────

    private static IllegalStateException sqlFailure(String operation, SQLException e) {
        return new IllegalStateException("mysql run store: " + operation + " 失败", e);
    }

    private static Instant instant(ResultSet rs, int index) throws SQLException {
        Timestamp ts = rs.getTimestamp(index);
        return ts == null ? null : ts.toInstant();
    }

    private static void setInstant(PreparedStatement ps, int index, Instant value)
            throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.TIMESTAMP);
        } else {
            ps.setTimestamp(index, Timestamp.from(value));
        }
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private static String attachmentsJson(List<String> attachments) {
        try {
            return MAPPER.writeValueAsString(attachments == null ? List.of() : attachments);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("attachments 序列化失败", e);
        }
    }

    private static List<String> parseAttachments(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return List.of(MAPPER.readValue(json, String[].class));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return List.of();
        }
    }

    private static void setString(PreparedStatement ps, int index, String value)
            throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.VARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private static RunRecord mapRun(ResultSet rs) throws SQLException {
        return new RunRecord(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                RunKind.fromWire(rs.getString(6)),
                rs.getString(7),
                rs.getString(8),
                RunStatus.fromWire(rs.getString(9)),
                rs.getInt(10),
                rs.getString(11),
                rs.getString(12),
                rs.getLong(13),
                instant(rs, 14),
                instant(rs, 15),
                rs.getString(16),
                rs.getString(17),
                rs.getString(18),
                instant(rs, 19),
                rs.getString(20),
                rs.getString(21),
                rs.getInt(22),
                rs.getInt(23),
                rs.getInt(24),
                rs.getLong(25),
                instant(rs, 26),
                instant(rs, 27),
                instant(rs, 28),
                instant(rs, 29),
                instant(rs, 30),
                rs.getInt(31),
                rs.getInt(32),
                instant(rs, 33),
                rs.getLong(34),
                rs.getString(35),
                instant(rs, 36),
                rs.getString(37),
                rs.getString(38),
                rs.getString(39),
                rs.getString(40));
    }

    private static List<RunRecord> readRuns(PreparedStatement ps) throws SQLException {
        List<RunRecord> out = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(mapRun(rs));
            }
        }
        return out;
    }

    private static List<RunSteer> readSteers(PreparedStatement ps) throws SQLException {
        List<RunSteer> out = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new RunSteer(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), instant(rs, 6), instant(rs, 7)));
            }
        }
        return out;
    }

    /** MySQL 事务内视图（同连接）。 */
    private static final class MysqlTx implements RunTx {
        private final Connection conn;

        MysqlTx(Connection conn) {
            this.conn = conn;
        }

        @Override
        public Connection connection() {
            return conn;
        }

        @Override
        public Instant now() {
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT NOW(6)")) {
                if (!rs.next()) {
                    throw new IllegalStateException("mysql run store: SELECT NOW(6) 无结果");
                }
                return rs.getTimestamp(1).toInstant();
            } catch (SQLException e) {
                throw sqlFailure("now", e);
            }
        }

        @Override
        public RunRecord findRun(String runId) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT " + RUN_COLUMNS + " FROM runs WHERE run_id = ?")) {
                ps.setString(1, runId);
                List<RunRecord> rows = readRuns(ps);
                return rows.isEmpty() ? null : rows.get(0);
            } catch (SQLException e) {
                throw sqlFailure("findRun", e);
            }
        }

        @Override
        public RunRecord lockRun(String runId) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT " + RUN_COLUMNS + " FROM runs WHERE run_id = ? FOR UPDATE")) {
                ps.setString(1, runId);
                List<RunRecord> rows = readRuns(ps);
                return rows.isEmpty() ? null : rows.get(0);
            } catch (SQLException e) {
                throw sqlFailure("lockRun", e);
            }
        }

        @Override
        public void lockThreadIndex(String threadId) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT thread_id FROM thread_index WHERE thread_id = ? FOR UPDATE")) {
                ps.setString(1, threadId);
                try (ResultSet rs = ps.executeQuery()) {
                    // 行存在则由 InnoDB 行锁串行化；行缺席不建占位行（用户 guard 兜底）。
                }
            } catch (SQLException e) {
                throw sqlFailure("lockThreadIndex", e);
            }
        }

        @Override
        public void lockUserGuard(String userId) {
            // ON DUPLICATE KEY UPDATE 直接取 X 锁建门（避免 INSERT IGNORE 共享锁
            // 升级 SELECT ... FOR UPDATE 排他锁时多事务互等死锁/重试耗尽）。
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO user_run_guards (user_id) VALUES (?)"
                            + " ON DUPLICATE KEY UPDATE user_id = user_id")) {
                ps.setString(1, userId);
                ps.executeUpdate();
            } catch (SQLException e) {
                throw sqlFailure("lockUserGuard.insert", e);
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT user_id FROM user_run_guards WHERE user_id = ? FOR UPDATE")) {
                ps.setString(1, userId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new IllegalStateException("user_run_guards 行未建立: " + userId);
                    }
                }
            } catch (SQLException e) {
                throw sqlFailure("lockUserGuard.select", e);
            }
        }

        @Override
        public List<RunRecord> listOccupyingRunsByThread(String threadId) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT " + RUN_COLUMNS + " FROM runs WHERE thread_id = ? AND status IN "
                            + OCCUPYING_STATUSES + " ORDER BY created_at ASC, run_id ASC FOR UPDATE")) {
                ps.setString(1, threadId);
                return readRuns(ps);
            } catch (SQLException e) {
                throw sqlFailure("listOccupyingRunsByThread", e);
            }
        }

        @Override
        public List<RunRecord> listOccupyingRunsByUser(String userId) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT " + RUN_COLUMNS + " FROM runs WHERE user_id = ? AND status IN "
                            + OCCUPYING_STATUSES + " ORDER BY created_at ASC, run_id ASC FOR UPDATE")) {
                ps.setString(1, userId);
                return readRuns(ps);
            } catch (SQLException e) {
                throw sqlFailure("listOccupyingRunsByUser", e);
            }
        }

        @Override
        public void insertRun(RunInsert run) {
            String sql = "INSERT INTO runs (run_id, user_id, module, graph_module, thread_id,"
                    + " kind, mode, profile, status, attempt, lease_epoch, prompt_tokens,"
                    + " completion_tokens, llm_calls, last_seq, created_at, updated_at,"
                    + " dispatch_seq, busy_retries, queued_at, events_pruned_before_seq,"
                    + " resume_of, turn_node_id, tenant_id, parent_run_id, root_run_id, agent_id)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'queued', 0, 0,"
                    + " 0, 0, 0, 0, NOW(6), NOW(6), 0, 0, NOW(6), 0, ?, ?, ?, ?, ?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, run.runId());
                ps.setString(2, run.userId());
                ps.setString(3, run.module());
                ps.setString(4, run.graphModule());
                ps.setString(5, run.threadId());
                ps.setString(6, run.kind().wire());
                ps.setString(7, run.mode());
                ps.setString(8, run.profile());
                setString(ps, 9, run.resumeOf());
                setString(ps, 10, run.turnNodeId());
                ps.setString(11, run.tenantId());
                setString(ps, 12, run.parentRunId().isEmpty() ? null : run.parentRunId());
                setString(ps, 13, run.rootRunId().isEmpty() ? null : run.rootRunId());
                setString(ps, 14, run.agentId().isEmpty() ? null : run.agentId());
                ps.executeUpdate();
            } catch (SQLException e) {
                if (e.getErrorCode() == 1062) {
                    String reason = run.resumeOf() != null && String.valueOf(e.getMessage())
                            .contains("uk_runs_resume_of")
                            ? "resume_conflict" : "run_exists";
                    throw new RunConflictException(reason,
                            "run 唯一约束冲突（" + reason + "）: " + run.runId(), null, null);
                }
                throw sqlFailure("insertRun", e);
            }
        }

        @Override
        public void insertRunInput(RunInput input) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO run_inputs (run_id, message, attachments_json, parent_node_id,"
                            + " regenerate, created_at) VALUES (?, ?, ?, ?, ?, NOW(6))")) {
                ps.setString(1, input.runId());
                ps.setString(2, input.message());
                ps.setString(3, attachmentsJson(input.attachments()));
                setString(ps, 4, input.parentNodeId());
                ps.setBoolean(5, input.regenerate());
                ps.executeUpdate();
            } catch (SQLException e) {
                throw sqlFailure("insertRunInput", e);
            }
        }

        @Override
        public void updateRun(RunRecord run) {
            String sql = "UPDATE runs SET user_id = ?, module = ?, graph_module = ?,"
                    + " thread_id = ?, kind = ?, mode = ?, profile = ?, status = ?, attempt = ?,"
                    + " outcome = ?, lease_owner = ?, lease_epoch = ?, lease_expires_at = ?,"
                    + " heartbeat_at = ?, resume_of = ?, consumed_by_run_id = ?,"
                    + " turn_node_id = ?, cancel_requested_at = ?, error_code = ?,"
                    + " error_message = ?, prompt_tokens = ?, completion_tokens = ?,"
                    + " llm_calls = ?, last_seq = ?, finalized_at = ?, started_at = ?,"
                    + " ended_at = ?, updated_at = NOW(6), dispatch_seq = ?, busy_retries = ?,"
                    + " queued_at = ?, events_pruned_before_seq = ?,"
                    + " finalizer_claim_token = ?, finalizer_claimed_at = ?,"
                    + " tenant_id = ?, parent_run_id = ?, root_run_id = ?, agent_id = ? WHERE run_id = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, run.userId());
                ps.setString(2, run.module());
                ps.setString(3, run.graphModule());
                ps.setString(4, run.threadId());
                ps.setString(5, run.kind().wire());
                ps.setString(6, run.mode());
                ps.setString(7, run.profile());
                ps.setString(8, run.status().wire());
                ps.setInt(9, run.attempt());
                setString(ps, 10, run.outcome());
                setString(ps, 11, run.leaseOwner());
                ps.setLong(12, run.leaseEpoch());
                setInstant(ps, 13, run.leaseExpiresAt());
                setInstant(ps, 14, run.heartbeatAt());
                setString(ps, 15, run.resumeOf());
                setString(ps, 16, run.consumedByRunId());
                setString(ps, 17, run.turnNodeId());
                setInstant(ps, 18, run.cancelRequestedAt());
                setString(ps, 19, run.errorCode());
                setString(ps, 20, run.errorMessage());
                ps.setInt(21, run.promptTokens());
                ps.setInt(22, run.completionTokens());
                ps.setInt(23, run.llmCalls());
                ps.setLong(24, run.lastSeq());
                setInstant(ps, 25, run.finalizedAt());
                setInstant(ps, 26, run.startedAt());
                setInstant(ps, 27, run.endedAt());
                ps.setInt(28, run.dispatchSeq());
                ps.setInt(29, run.busyRetries());
                setInstant(ps, 30, run.queuedAt());
                ps.setLong(31, run.eventsPrunedBeforeSeq());
                setString(ps, 32, run.finalizerClaimToken());
                setInstant(ps, 33, run.finalizerClaimedAt());
                ps.setString(34, run.tenantId());
                setString(ps, 35, run.parentRunId().isEmpty() ? null : run.parentRunId());
                setString(ps, 36, run.rootRunId().isEmpty() ? null : run.rootRunId());
                setString(ps, 37, run.agentId().isEmpty() ? null : run.agentId());
                ps.setString(38, run.runId());
                if (ps.executeUpdate() != 1) {
                    throw new RunNotFoundException(run.runId());
                }
            } catch (SQLException e) {
                throw sqlFailure("updateRun", e);
            }
        }

        @Override
        public String enqueueDispatch(String runId, long delaySeconds) {
            return RunDispatch.enqueue(conn, runId, delaySeconds);
        }

        @Override
        public List<Long> appendEvents(String runId, String leaseOwner, long leaseEpoch,
                                       int attempt, List<RunEventDraft> events) {
            if (events == null || events.isEmpty()) {
                return List.of();
            }
            int count = events.size();
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE runs SET last_seq = last_seq + ?, updated_at = NOW(6)"
                            + " WHERE run_id = ? AND lease_owner = ? AND lease_epoch = ?"
                            + " AND status = 'running'")) {
                ps.setInt(1, count);
                ps.setString(2, runId);
                ps.setString(3, leaseOwner);
                ps.setLong(4, leaseEpoch);
                if (ps.executeUpdate() != 1) {
                    throw new RunLeaseLostException(runId, leaseOwner, leaseEpoch);
                }
            } catch (SQLException e) {
                throw sqlFailure("appendEvents.fence", e);
            }
            long lastSeq;
            int rowAttempt;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT last_seq, attempt FROM runs WHERE run_id = ?")) {
                ps.setString(1, runId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new RunLeaseLostException(runId, leaseOwner, leaseEpoch);
                    }
                    lastSeq = rs.getLong(1);
                    rowAttempt = attempt > 0 ? attempt : rs.getInt(2);
                }
            } catch (SQLException e) {
                throw sqlFailure("appendEvents.readSeq", e);
            }
            long firstSeq = lastSeq - count + 1;
            List<Long> seqs = new ArrayList<>(count);
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO run_events (run_id, seq, attempt, event_type, event_json)"
                            + " VALUES (?, ?, ?, ?, ?)")) {
                long seq = firstSeq;
                for (RunEventDraft draft : events) {
                    ps.setString(1, runId);
                    ps.setLong(2, seq);
                    ps.setInt(3, rowAttempt);
                    ps.setString(4, draft.eventType());
                    ps.setString(5, draft.eventJson());
                    ps.addBatch();
                    seqs.add(seq);
                    seq++;
                }
                ps.executeBatch();
            } catch (SQLException e) {
                throw sqlFailure("appendEvents.insert", e);
            }
            return List.copyOf(seqs);
        }

        @Override
        public int pruneRunEvents(String runId, int keep) {
            int max = Math.max(1, keep);
            try {
                long total;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT COUNT(*) FROM run_events WHERE run_id = ?")) {
                    ps.setString(1, runId);
                    try (ResultSet rs = ps.executeQuery()) {
                        total = rs.next() ? rs.getLong(1) : 0L;
                    }
                }
                if (total <= max) {
                    return 0;
                }
                long cutoff;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT seq FROM run_events WHERE run_id = ?"
                                + " ORDER BY seq DESC LIMIT 1 OFFSET ?")) {
                    ps.setString(1, runId);
                    ps.setInt(2, max);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            return 0;
                        }
                        cutoff = rs.getLong(1);
                    }
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "DELETE FROM run_events WHERE run_id = ? AND seq <= ?")) {
                    ps.setString(1, runId);
                    ps.setLong(2, cutoff);
                    ps.executeUpdate();
                }
                return (int) cutoff;
            } catch (SQLException e) {
                throw sqlFailure("pruneRunEvents", e);
            }
        }

        @Override
        public long insertSteer(String runId, String userId, String kind, String content) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO run_steers (run_id, user_id, kind, content, created_at)"
                            + " VALUES (?, ?, ?, ?, NOW(6))", Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, runId);
                ps.setString(2, userId);
                ps.setString(3, kind);
                ps.setString(4, content);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("run_steers 未返回自增 id");
                    }
                    return keys.getLong(1);
                }
            } catch (SQLException e) {
                throw sqlFailure("insertSteer", e);
            }
        }

        @Override
        public long countPendingSteers(String runId) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM run_steers WHERE run_id = ? AND consumed_at IS NULL")) {
                ps.setString(1, runId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            } catch (SQLException e) {
                throw sqlFailure("countPendingSteers", e);
            }
        }

        @Override
        public List<RunSteer> lockPendingSteers(String runId, int limit) {
            int max = limit <= 0 ? Integer.MAX_VALUE : limit;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, run_id, user_id, kind, content, consumed_at, created_at"
                            + " FROM run_steers WHERE run_id = ? AND consumed_at IS NULL"
                            + " ORDER BY id ASC LIMIT ? FOR UPDATE")) {
                ps.setString(1, runId);
                ps.setInt(2, max);
                return readSteers(ps);
            } catch (SQLException e) {
                throw sqlFailure("lockPendingSteers", e);
            }
        }

        @Override
        public int markSteersConsumed(List<Long> ids) {
            if (ids == null || ids.isEmpty()) {
                return 0;
            }
            StringJoiner marks = new StringJoiner(", ");
            for (int i = 0; i < ids.size(); i++) {
                marks.add("?");
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE run_steers SET consumed_at = NOW(6) WHERE id IN (" + marks
                            + ") AND consumed_at IS NULL")) {
                for (int i = 0; i < ids.size(); i++) {
                    ps.setLong(i + 1, ids.get(i));
                }
                return ps.executeUpdate();
            } catch (SQLException e) {
                throw sqlFailure("markSteersConsumed", e);
            }
        }

        @Override
        public void insertThreadDeletion(String threadId) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT IGNORE INTO thread_deletions (thread_id, deleted_at) VALUES (?, NOW(6))")) {
                ps.setString(1, threadId);
                ps.executeUpdate();
            } catch (SQLException e) {
                throw sqlFailure("insertThreadDeletion", e);
            }
        }

        @Override
        public boolean isThreadDeleted(String threadId) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT 1 FROM thread_deletions WHERE thread_id = ? LIMIT 1")) {
                ps.setString(1, threadId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            } catch (SQLException e) {
                throw sqlFailure("isThreadDeleted", e);
            }
        }

        @Override
        public void insertUsageRecords(List<UsageRecordDraft> records) {
            if (records == null || records.isEmpty()) {
                return;
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO usage_records (run_id, user_id, module, thread_id, source,"
                            + " profile, model, prompt_tokens, completion_tokens, total_tokens,"
                            + " duration_ms, ok, fallback_index, error_kind, attempt)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                for (UsageRecordDraft r : records) {
                    setString(ps, 1, r.runId());
                    setString(ps, 2, r.userId());
                    setString(ps, 3, r.module());
                    setString(ps, 4, r.threadId());
                    ps.setString(5, r.source());
                    ps.setString(6, r.profile());
                    ps.setString(7, r.model());
                    ps.setInt(8, r.promptTokens());
                    ps.setInt(9, r.completionTokens());
                    ps.setInt(10, r.totalTokens());
                    ps.setInt(11, r.durationMs());
                    ps.setBoolean(12, r.ok());
                    ps.setInt(13, r.fallbackIndex());
                    setString(ps, 14, r.errorKind());
                    ps.setInt(15, r.attempt());
                    ps.addBatch();
                }
                ps.executeBatch();
            } catch (SQLException e) {
                throw sqlFailure("insertUsageRecords", e);
            }
        }
    }
}
