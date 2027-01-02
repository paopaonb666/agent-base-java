package io.github.paopaonb666.agentbase.extensions.toollog;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import io.github.paopaonb666.agentbase.core.config.Settings;

/**
 * 工具调用审计记录器的两后端实现 + 装配工厂（对应 Python 侧
 * {@code extensions/toollog.py} 的 Recorder 与
 * {@code build_tool_call_recorder}）。
 *
 * <p>memory → 进程内环形缓冲；mysql → 共享 HikariCP 池写表（审计是低频
 * 旁路流量）。总开关关闭或后端未知时工厂返回 null。ADR-016 起 sqlite
 * 后端已移除。
 */
public final class ToolCallLoggers {

    private static final Logger LOG = LoggerFactory.getLogger(ToolCallLoggers.class);

    private static final String MYSQL_DDL = """
            CREATE TABLE IF NOT EXISTS tool_call_records (
              id BIGINT NOT NULL AUTO_INCREMENT,
              call_id VARCHAR(32) NOT NULL DEFAULT '',
              thread_id VARCHAR(190) NOT NULL DEFAULT '',
              module VARCHAR(64) NOT NULL DEFAULT '',
              request_id VARCHAR(64) NOT NULL DEFAULT '',
              tool VARCHAR(128) NOT NULL,
              args_json TEXT,
              result_text TEXT,
              status VARCHAR(16) NOT NULL,
              error_text TEXT,
              duration_ms INT,
              created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
              tenant_id VARCHAR(64) NOT NULL DEFAULT 'default',
              run_id VARCHAR(64) NOT NULL DEFAULT '',
              policy_decision VARCHAR(32) NOT NULL DEFAULT '',
              approval_id VARCHAR(64) NOT NULL DEFAULT '',
              sandbox_id VARCHAR(64) NOT NULL DEFAULT '',
              args_digest CHAR(64) NOT NULL DEFAULT '',
              result_digest CHAR(64) NOT NULL DEFAULT '',
              attempt INT NOT NULL DEFAULT 1,
              error_code VARCHAR(48) NOT NULL DEFAULT '',
              PRIMARY KEY (id),
              KEY idx_tcr_thread (thread_id),
              KEY idx_tcr_run (run_id, created_at)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;

    private static final String INSERT_SQL =
            "INSERT INTO tool_call_records (call_id, thread_id, module, request_id, tool,"
                    + " args_json, result_text, status, error_text, duration_ms, created_at,"
                    + " tenant_id, run_id, policy_decision, approval_id, sandbox_id,"
                    + " args_digest, result_digest, attempt, error_code)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String FULL_COLUMNS =
            "call_id, thread_id, module, request_id, tool, args_json, result_text, status,"
                    + " error_text, duration_ms, tenant_id, run_id, policy_decision, approval_id,"
                    + " sandbox_id, args_digest, result_digest, attempt, error_code";

    private static final List<String> EXTRA_COLUMNS = List.of(
            "ALTER TABLE tool_call_records ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'default'",
            "ALTER TABLE tool_call_records ADD COLUMN run_id VARCHAR(64) NOT NULL DEFAULT ''",
            "ALTER TABLE tool_call_records ADD COLUMN policy_decision VARCHAR(32) NOT NULL DEFAULT ''",
            "ALTER TABLE tool_call_records ADD COLUMN approval_id VARCHAR(64) NOT NULL DEFAULT ''",
            "ALTER TABLE tool_call_records ADD COLUMN sandbox_id VARCHAR(64) NOT NULL DEFAULT ''",
            "ALTER TABLE tool_call_records ADD COLUMN args_digest CHAR(64) NOT NULL DEFAULT ''",
            "ALTER TABLE tool_call_records ADD COLUMN result_digest CHAR(64) NOT NULL DEFAULT ''",
            "ALTER TABLE tool_call_records ADD COLUMN attempt INT NOT NULL DEFAULT 1",
            "ALTER TABLE tool_call_records ADD COLUMN error_code VARCHAR(48) NOT NULL DEFAULT ''");

    private static void ensureExtraColumns(Connection conn) {
        for (String ddl : EXTRA_COLUMNS) {
            try (Statement st = conn.createStatement()) {
                st.execute(ddl);
            } catch (SQLException ignored) {
            }
        }
    }

    private static final String SELECT_SQL =
            "SELECT call_id, thread_id, module, request_id, tool, args_json, result_text,"
                    + " status, error_text, duration_ms FROM tool_call_records"
                    + " WHERE thread_id = ? ORDER BY id DESC LIMIT ? OFFSET ?";

    private ToolCallLoggers() {}

    /** 进程内环形缓冲；memory 后端（重启即丢）与测试用。 */
    public static final class MemoryToolCallRecorder implements ToolCallRecorder {
        private final Deque<ToolCallRecord> records = new ArrayDeque<>();
        private final Object lock = new Object();

        @Override
        public void record(ToolCallRecord record) {
            synchronized (lock) {
                records.addLast(record);
                while (records.size() > ToolCallRecord.MEMORY_MAX_RECORDS) {
                    records.removeFirst();
                }
            }
        }

        @Override
        public List<Map<String, Object>> listForThread(String threadId, int limit) {
            List<ToolCallRecord> matched = new ArrayList<>();
            synchronized (lock) {
                for (ToolCallRecord r : records) {
                    if (r.threadId().equals(threadId)) {
                        matched.add(r);
                    }
                }
            }
            return tailWindow(matched, limit, 0);
        }

        @Override
        public List<Map<String, Object>> listForThread(String threadId, int limit, int offset) {
            List<ToolCallRecord> matched = new ArrayList<>();
            synchronized (lock) {
                for (ToolCallRecord r : records) {
                    if (r.threadId().equals(threadId)) {
                        matched.add(r);
                    }
                }
            }
            return tailWindow(matched, limit, offset);
        }

        @Override
        public List<Map<String, Object>> listForThread(String threadId, int limit, int offset,
                                                       Double sinceEpochSeconds,
                                                       Double untilEpochSeconds) {
            List<ToolCallRecord> matched = new ArrayList<>();
            synchronized (lock) {
                for (ToolCallRecord r : records) {
                    if (!r.threadId().equals(threadId)) {
                        continue;
                    }
                    double ts = r.createdAtMillis() / 1000.0;
                    if (sinceEpochSeconds != null && ts < sinceEpochSeconds) {
                        continue;
                    }
                    if (untilEpochSeconds != null && ts > untilEpochSeconds) {
                        continue;
                    }
                    matched.add(r);
                }
            }
            return tailWindow(matched, limit, offset);
        }

        @Override
        public List<Map<String, Object>> listForRun(String runId, int limit, int offset) {
            List<ToolCallRecord> matched = new ArrayList<>();
            synchronized (lock) {
                for (ToolCallRecord r : records) {
                    if (r.runId().equals(runId)) {
                        matched.add(r);
                    }
                }
            }
            return tailWindow(matched, limit, offset);
        }

        @Override
        public java.util.Optional<Map<String, Object>> findByCallId(String callId) {
            synchronized (lock) {
                for (ToolCallRecord r : records) {
                    if (r.callId().equals(callId)) {
                        return java.util.Optional.of(r.asDict());
                    }
                }
            }
            return java.util.Optional.empty();
        }

        @Override
        public long countForThread(String threadId, Double sinceEpochSeconds,
                                   Double untilEpochSeconds) {
            long count = 0;
            synchronized (lock) {
                for (ToolCallRecord r : records) {
                    if (!r.threadId().equals(threadId)) {
                        continue;
                    }
                    double ts = r.createdAtMillis() / 1000.0;
                    if (sinceEpochSeconds != null && ts < sinceEpochSeconds) {
                        continue;
                    }
                    if (untilEpochSeconds != null && ts > untilEpochSeconds) {
                        continue;
                    }
                    count++;
                }
            }
            return count;
        }

        @Override
        public long deleteOlderThan(double cutoffEpochSeconds) {
            long cutoffMillis = (long) (cutoffEpochSeconds * 1000.0);
            long removed = 0;
            synchronized (lock) {
                java.util.Iterator<ToolCallRecord> it = records.iterator();
                while (it.hasNext()) {
                    if (it.next().createdAtMillis() < cutoffMillis) {
                        it.remove();
                        removed++;
                    }
                }
            }
            return removed;
        }

        /**
         * A-#217 尾窗切片：时间升序列表取「最新 offset+limit 条中的
         * offset 之后段」——offset 从最新一端跳过（与 #204 同语义）。
         */
        private static List<Map<String, Object>> tailWindow(List<ToolCallRecord> matched,
                                                            int limit, int offset) {
            int from = Math.max(0, matched.size() - limit - Math.max(0, offset));
            int to = Math.max(from, matched.size() - Math.max(0, offset));
            return matched.subList(from, to).stream()
                    .map(ToolCallRecord::asDict)
                    .toList();
        }
    }

    /** MySQL 审计表：共享 HikariCP 池写表（审计是低频旁路流量）。 */
    public static final class MySqlToolCallRecorder implements ToolCallRecorder {
        private final Settings settings;
        private volatile boolean tableReady = false;

        public MySqlToolCallRecorder(Settings settings) {
            this.settings = settings;
        }

        private Connection connect() throws SQLException {
            var s = settings.checkpointer;
            // #161：短连接换共享 HikariCP 池（与 checkpointer/core store/
            // 记忆 store 同批合并）；A-5：URL 规范串单源 MySqlPools.jdbcUrl
            // ——此前拼裸 URL（无 query 参数），同库同账号也 split 第二池。
            return io.github.paopaonb666.agentbase.core.storage.MySqlPools.pool(
                    io.github.paopaonb666.agentbase.core.storage.MySqlPools.jdbcUrl(
                            s.mysqlHost, s.mysqlPort, s.mysqlDatabase),
                    s.mysqlUser, s.mysqlPassword.value()).getConnection();
        }

        @Override
        public void record(ToolCallRecord record) {
            try (Connection conn = connect()) {
                if (!tableReady) {
                    try (Statement st = conn.createStatement()) {
                        st.execute(MYSQL_DDL);
                    }
                    ensureExtraColumns(conn);
                    tableReady = true;
                }
                try (PreparedStatement ps = conn.prepareStatement(INSERT_SQL)) {
                    ps.setString(1, record.callId());
                    ps.setString(2, record.threadId());
                    ps.setString(3, record.module());
                    ps.setString(4, record.requestId());
                    ps.setString(5, record.tool());
                    ps.setString(6, record.argsJson());
                    ps.setString(7, record.resultText());
                    ps.setString(8, record.status());
                    ps.setString(9, record.errorText());
                    ps.setLong(10, record.durationMs());
                    ps.setTimestamp(11, new java.sql.Timestamp(record.createdAtMillis()));
                    ps.setString(12, record.tenantId());
                    ps.setString(13, record.runId());
                    ps.setString(14, record.policyDecision());
                    ps.setString(15, record.approvalId());
                    ps.setString(16, record.sandboxId());
                    ps.setString(17, record.argsDigest());
                    ps.setString(18, record.resultDigest());
                    ps.setInt(19, record.attempt());
                    ps.setString(20, record.errorCode());
                    ps.executeUpdate();
                }
            } catch (SQLException e) {
                LOG.error("toollog: mysql insert failed", e);
            }
        }

        @Override
        public List<Map<String, Object>> listForThread(String threadId, int limit) {
            return listForThread(threadId, limit, 0);
        }

        @Override
        public List<Map<String, Object>> listForThread(String threadId, int limit, int offset) {
            List<Object[]> rows = new ArrayList<>();
            try (Connection conn = connect();
                 PreparedStatement ps = conn.prepareStatement(SELECT_SQL)) {
                ps.setString(1, threadId);
                ps.setInt(2, limit);
                ps.setInt(3, Math.max(0, offset));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rows.add(new Object[]{
                                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                                rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8),
                                rs.getString(9), rs.getObject(10)});
                    }
                }
            } catch (SQLException e) {
                LOG.error("toollog: mysql query failed", e);
                return List.of();
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (int i = rows.size() - 1; i >= 0; i--) {
                out.add(ToolCallRecord.rowToDict(rows.get(i)));
            }
            return out;
        }

        @Override
        public List<Map<String, Object>> listForThread(String threadId, int limit, int offset,
                                                       Double sinceEpochSeconds,
                                                       Double untilEpochSeconds) {
            StringBuilder sql = new StringBuilder(
                    "SELECT call_id, thread_id, module, request_id, tool, args_json, result_text,"
                            + " status, error_text, duration_ms FROM tool_call_records"
                            + " WHERE thread_id = ?");
            List<Object> params = new ArrayList<>();
            params.add(threadId);
            if (sinceEpochSeconds != null) {
                sql.append(" AND created_at >= ?");
                params.add(new java.sql.Timestamp((long) (sinceEpochSeconds * 1000.0)));
            }
            if (untilEpochSeconds != null) {
                sql.append(" AND created_at <= ?");
                params.add(new java.sql.Timestamp((long) (untilEpochSeconds * 1000.0)));
            }
            sql.append(" ORDER BY id DESC LIMIT ? OFFSET ?");
            params.add(limit);
            params.add(Math.max(0, offset));
            List<Object[]> rows = new ArrayList<>();
            try (Connection conn = connect();
                 PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                for (int i = 0; i < params.size(); i++) {
                    ps.setObject(i + 1, params.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rows.add(new Object[]{
                                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                                rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8),
                                rs.getString(9), rs.getObject(10)});
                    }
                }
            } catch (SQLException e) {
                LOG.error("toollog: mysql query failed", e);
                return List.of();
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (int i = rows.size() - 1; i >= 0; i--) {
                out.add(ToolCallRecord.rowToDict(rows.get(i)));
            }
            return out;
        }

        @Override
        public long countForThread(String threadId, Double sinceEpochSeconds,
                                   Double untilEpochSeconds) {
            StringBuilder sql = new StringBuilder(
                    "SELECT COUNT(*) FROM tool_call_records WHERE thread_id = ?");
            List<Object> params = new ArrayList<>();
            params.add(threadId);
            if (sinceEpochSeconds != null) {
                sql.append(" AND created_at >= ?");
                params.add(new java.sql.Timestamp((long) (sinceEpochSeconds * 1000.0)));
            }
            if (untilEpochSeconds != null) {
                sql.append(" AND created_at <= ?");
                params.add(new java.sql.Timestamp((long) (untilEpochSeconds * 1000.0)));
            }
            try (Connection conn = connect();
                 PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                for (int i = 0; i < params.size(); i++) {
                    ps.setObject(i + 1, params.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            } catch (SQLException e) {
                LOG.error("toollog: mysql count failed", e);
                return -1;
            }
        }

        @Override
        public List<Map<String, Object>> listForRun(String runId, int limit, int offset) {
            String sql = "SELECT " + FULL_COLUMNS + " FROM tool_call_records"
                    + " WHERE run_id = ? ORDER BY id DESC LIMIT ? OFFSET ?";
            List<Map<String, Object>> out = new ArrayList<>();
            try (Connection conn = connect();
                 PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, runId);
                ps.setInt(2, Math.max(1, limit));
                ps.setInt(3, Math.max(0, offset));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(ToolCallRecord.rowToDictFull(readFullRow(rs)));
                    }
                }
            } catch (SQLException e) {
                LOG.error("toollog: mysql run query failed", e);
                return List.of();
            }
            java.util.Collections.reverse(out);
            return out;
        }

        @Override
        public java.util.Optional<Map<String, Object>> findByCallId(String callId) {
            String sql = "SELECT " + FULL_COLUMNS + " FROM tool_call_records"
                    + " WHERE call_id = ? ORDER BY id DESC LIMIT 1";
            try (Connection conn = connect();
                 PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, callId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return java.util.Optional.of(ToolCallRecord.rowToDictFull(readFullRow(rs)));
                    }
                }
            } catch (SQLException e) {
                LOG.error("toollog: mysql call query failed", e);
            }
            return java.util.Optional.empty();
        }

        private static Object[] readFullRow(ResultSet rs) throws SQLException {
            return new Object[]{
                    rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                    rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8),
                    rs.getString(9), rs.getObject(10), rs.getString(11), rs.getString(12),
                    rs.getString(13), rs.getString(14), rs.getString(15), rs.getString(16),
                    rs.getString(17), rs.getObject(18), rs.getString(19)};
        }

        @Override
        public long deleteOlderThan(double cutoffEpochSeconds) {
            try (Connection conn = connect()) {
                if (!tableReady) {
                    try (Statement st = conn.createStatement()) {
                        st.execute(MYSQL_DDL);
                    }
                    tableReady = true;
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "DELETE FROM tool_call_records WHERE created_at < ?")) {
                    ps.setTimestamp(1, new java.sql.Timestamp((long) (cutoffEpochSeconds * 1000.0)));
                    return ps.executeUpdate();
                }
            } catch (SQLException e) {
                LOG.error("toollog: mysql delete_older_than failed", e);
                return 0;
            }
        }
    }

    /** 按 settings 装配审计记录器；总开关关闭或后端未知时返回 null。 */
    public static ToolCallRecorder build(Settings settings) {
        if (!settings.toolkit.callLogEnabled) {
            return null;
        }
        String backend = settings.checkpointer.backend;
        return switch (backend) {
            case "memory" -> new MemoryToolCallRecorder();
            case "mysql" -> new MySqlToolCallRecorder(settings);
            default -> {
                LOG.warn("toollog: unknown checkpointer backend '{}'; tool call audit disabled", backend);
                yield null;
            }
        };
    }
}
