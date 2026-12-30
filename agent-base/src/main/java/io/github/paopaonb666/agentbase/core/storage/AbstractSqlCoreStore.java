package io.github.paopaonb666.agentbase.core.storage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/**
 * MySQL 基座存储的 DML 与行编解码（对应 Python 侧 {@code sql_base.py} 的
 * {@code _CoreSqlStoreBase}）。
 *
 * <p>所有 SQL 用 JDBC {@code ?} 占位符书写，无需 Python 侧 {@code ?} →
 * {@code %s} 的执行前整体替换（本项目语句不含字面问号的前提同样成立）。
 * 整行覆盖式写入用 MySQL 的 {@code REPLACE INTO}——"遇冲突删旧插新"的
 * 原子语义，要求提供全列值；缺席才插入用 {@code INSERT IGNORE INTO}。
 *
 * <p>子类只需提供两个连接原语（{@link #execute} / {@link #fetchAll}）、
 * 时间戳互转与建表自举；高层仓储方法全部在此共享。ADR-016 起 sqlite
 * 后端已移除。
 */
abstract class AbstractSqlCoreStore implements CoreStore, CoreStore.ClaimOrGetAware {

    /** tasks_json 的编解码（对应 Python json.dumps/loads；Jackson 不转义非 ASCII）。 */
    static final ObjectMapper TASKS_JSON = new ObjectMapper();

    /** 一行 thread_index 的列清单（读取顺序与 {@link #threadFromRow} 对齐）。 */
    private static final String THREAD_COLUMNS =
            "thread_id, user_id, module, title, created_at, updated_at";

    /**
     * 宽松时间戳解析：{@code yyyy-MM-dd HH:mm:ss} 带可选的微秒小数
     * （对应 Python {@code datetime.fromisoformat} 的兼容面）。
     */
    static final DateTimeFormatter FLEX_TS = new DateTimeFormatterBuilder()
            .appendPattern("yyyy-MM-dd HH:mm:ss")
            .optionalStart()
            .appendFraction(ChronoField.MICRO_OF_SECOND, 0, 6, true)
            .optionalEnd()
            .toFormatter();

    /** 微秒精度写入格式：线程列表的同秒并列依赖它稳定排序。 */
    static final DateTimeFormatter TS_WRITE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS");

    // ── 连接原语（子类实现） ────────────────────────────────────────

    /** 执行一条写语句，返回受影响行数；SQLException 由实现归一为运行时异常。 */
    protected abstract int execute(String sql, Object... params);

    /** 执行一条查询，返回按列顺序展开的行数组列表。 */
    protected abstract List<Object[]> fetchAll(String sql, Object... params);

    /** epoch 秒 → 存储时间戳（MySQL 是 LocalDateTime）。 */
    protected abstract Object toSqlTs(double epochSeconds);

    /** 存储时间戳 → epoch 秒；解析失败按当前时间兜底并记 WARNING。 */
    protected abstract double fromSqlTs(Object value);

    // ── 共享小工具 ──────────────────────────────────────────────────

    /** 整行覆盖式 upsert 的 SQL（占位符数量与列数一致）。 */
    private String replaceInto(String table, String... columns) {
        StringJoiner marks = new StringJoiner(", ");
        for (int i = 0; i < columns.length; i++) {
            marks.add("?");
        }
        return "REPLACE INTO %s (%s) VALUES (%s)".formatted(
                table, String.join(", ", columns), marks);
    }

    /** 缺席才插入的 SQL（claim 原语第一步；属主判定交给后面的条件 UPDATE）。 */
    private String insertIgnoreInto(String table, String... columns) {
        StringJoiner marks = new StringJoiner(", ");
        for (int i = 0; i < columns.length; i++) {
            marks.add("?");
        }
        return "INSERT IGNORE INTO %s (%s) VALUES (%s)".formatted(
                table, String.join(", ", columns), marks);
    }

    /** 绑定参数（全部用 setObject：本仓储的参数只会是字符串/数值/时间）。 */
    protected static void bind(PreparedStatement ps, Object[] params) throws SQLException {
        for (int i = 0; i < params.length; i++) {
            ps.setObject(i + 1, params[i]);
        }
    }

    /** epoch 秒 → 本地时区的 LocalDateTime（对应 Python datetime.fromtimestamp）。 */
    static LocalDateTime toLocalDateTime(double epochSeconds) {
        long whole = (long) Math.floor(epochSeconds);
        long nanos = (long) Math.round((epochSeconds - whole) * 1e9);
        return LocalDateTime.ofInstant(Instant.ofEpochSecond(whole, nanos), ZoneId.systemDefault());
    }

    /** LocalDateTime → epoch 秒（对应 Python datetime.timestamp()，微秒精度）。 */
    static double toEpochSeconds(LocalDateTime dateTime) {
        Instant instant = dateTime.atZone(ZoneId.systemDefault()).toInstant();
        return instant.getEpochSecond() + instant.getNano() / 1_000_000_000.0;
    }

    /** 当前时刻的 epoch 秒（对应 Python time.time()）。 */
    static double epochNow() {
        return System.currentTimeMillis() / 1000.0;
    }

    private static String str(Object value) {
        return value == null ? "" : value.toString();
    }

    /** 数值宽容转换（对应 Python int(cursor or 0)：null/空/坏值一律 0）。 */
    private static int toInt(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text && !text.isEmpty()) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                // 落到兜底 0。
            }
        }
        return 0;
    }

    /**
     * tasks_json → 任务清单；损坏/空 JSON 一律返回空清单（对应 Python
     * json.loads 失败 → {@code []}、非 list 也回 {@code []}）。清单里的
     * 非对象元素按 Port 载荷契约（List&lt;Map&gt;）丢弃。
     */
    private static List<Map<String, Object>> parseTasks(Object raw) {
        String json = raw == null ? "[]" : raw.toString();
        if (json.isEmpty()) {
            json = "[]";
        }
        try {
            JsonNode node = TASKS_JSON.readTree(json);
            List<Map<String, Object>> out = new ArrayList<>();
            if (node.isArray()) {
                for (JsonNode item : node) {
                    if (item.isObject()) {
                        out.add(TASKS_JSON.convertValue(item,
                                new TypeReference<Map<String, Object>>() {}));
                    }
                }
            }
            return out;
        } catch (JsonProcessingException e) {
            return new ArrayList<>();
        }
    }

    private static String writeTasksJson(List<Map<String, Object>> tasks) {
        try {
            return TASKS_JSON.writeValueAsString(tasks == null ? List.of() : tasks);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("计划任务清单无法 JSON 化", e);
        }
    }

    // ── 会话索引（thread_index；S1 线程作用域） ─────────────────────

    private ThreadIndexRecord threadFromRow(Object[] row) {
        return new ThreadIndexRecord(
                str(row[0]),
                str(row[1]),
                str(row[2]),
                str(row[3]),
                fromSqlTs(row[4]),
                fromSqlTs(row[5]));
    }

    @Override
    public void upsertThreadIndex(ThreadIndexRecord entry) {
        execute(replaceInto("thread_index",
                        "thread_id", "user_id", "module", "title", "created_at", "updated_at"),
                entry.threadId(), entry.userId(), entry.module(), entry.title(),
                toSqlTs(entry.createdAt()), toSqlTs(entry.updatedAt()));
    }

    @Override
    public ThreadIndexRecord getThreadIndex(String threadId) {
        List<Object[]> rows = fetchAll(
                "SELECT " + THREAD_COLUMNS + " FROM thread_index WHERE thread_id = ?", threadId);
        return rows.isEmpty() ? null : threadFromRow(rows.get(0));
    }

    @Override
    public ThreadIndexRecord claimThreadIndex(ThreadIndexRecord entry) {
        // 三条单语句各自原子（连接原语每语句独立提交）：并发首发同一
        // 线程时 INSERT IGNORE 只有一家生效，输家的 UPDATE 匹配
        // 0 行、SELECT 读到赢家的行——属主永远不会被翻转。不用
        // ON DUPLICATE KEY UPDATE ... WHERE：MySQL 5.7 不支持条件写法。
        // T3：SELECT 读空（并发删除落在 INSERT 与 SELECT 之间）时重试一次
        // （行已删则重新插入），仍空才抛错——绝不返回调用方 entry 冒充
        // 权威行（否则属主校验被穿透）。
        for (int attempt = 0; attempt < 2; attempt++) {
            execute(insertIgnoreInto("thread_index",
                            "thread_id", "user_id", "module", "title", "created_at", "updated_at"),
                    entry.threadId(), entry.userId(), entry.module(), entry.title(),
                    toSqlTs(entry.createdAt()), toSqlTs(entry.updatedAt()));
            execute("UPDATE thread_index SET updated_at = ? WHERE thread_id = ? AND user_id = ?",
                    toSqlTs(entry.updatedAt()), entry.threadId(), entry.userId());
            List<Object[]> rows = fetchAll(
                    "SELECT " + THREAD_COLUMNS + " FROM thread_index WHERE thread_id = ?",
                    entry.threadId());
            if (!rows.isEmpty()) {
                return threadFromRow(rows.get(0));
            }
        }
        throw new IllegalStateException(
                "thread_index 行在认领中消失（并发删除窗口）：" + entry.threadId());
    }

    @Override
    public ClaimResult claimOrGetThreadIndex(ThreadIndexRecord entry) {
        // WP2 条目 9：INSERT ... ON DUPLICATE KEY UPDATE 一次往返（属主一致才
        // 刷新 updated_at；属主不一致保持原行），随后 SELECT 权威行。created
        // 由受影响行数判定：1 = 新插，2 = 更新，0 = 属主不一致未更新。
        int affected = execute(
                "INSERT INTO thread_index (thread_id, user_id, module, title, created_at, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?)"
                        + " ON DUPLICATE KEY UPDATE updated_at = CASE WHEN user_id = VALUES(user_id)"
                        + " THEN VALUES(updated_at) ELSE updated_at END",
                entry.threadId(), entry.userId(), entry.module(), entry.title(),
                toSqlTs(entry.createdAt()), toSqlTs(entry.updatedAt()));
        List<Object[]> rows = fetchAll(
                "SELECT " + THREAD_COLUMNS + " FROM thread_index WHERE thread_id = ?",
                entry.threadId());
        if (rows.isEmpty()) {
            // 并发删除窗口：退回旧三步原语（重试一次）。
            ThreadIndexRecord row = claimThreadIndex(entry);
            return new ClaimResult(row, false);
        }
        return new ClaimResult(threadFromRow(rows.get(0)), affected == 1);
    }

    @Override
    public List<ThreadIndexRecord> listThreadIndexes(String userId, String module, int limit) {
        StringBuilder sql = new StringBuilder("SELECT ").append(THREAD_COLUMNS)
                .append(" FROM thread_index WHERE user_id = ?");
        List<Object> params = new ArrayList<>();
        params.add(userId);
        if (module != null) {
            sql.append(" AND module = ?");
            params.add(module);
        }
        // 微秒精度时间戳的字典序 = 时间序：ORDER BY updated_at DESC 即按最近优先。
        sql.append(" ORDER BY updated_at DESC, thread_id DESC LIMIT ?");
        params.add(Math.max(1, limit));
        List<Object[]> rows = fetchAll(sql.toString(), params.toArray());
        List<ThreadIndexRecord> out = new ArrayList<>();
        for (Object[] row : rows) {
            out.add(threadFromRow(row));
        }
        return out;
    }

    @Override
    public void deleteThreadIndex(String threadId) {
        execute("DELETE FROM thread_index WHERE thread_id = ?", threadId);
    }

    @Override
    public List<String> listIdleThreads(double olderThan, int limit) {
        List<Object[]> rows = fetchAll(
                "SELECT thread_id FROM thread_index WHERE updated_at < ?"
                        + " ORDER BY updated_at ASC, thread_id ASC LIMIT ?",
                toSqlTs(olderThan), Math.max(1, limit));
        List<String> out = new ArrayList<>(rows.size());
        for (Object[] row : rows) {
            out.add(String.valueOf(row[0]));
        }
        return out;
    }

    // ── 计划快照（plan_snapshots；M10 跨轮延续） ────────────────────

    /** plan_snapshots 写入列清单：{@code cursor} 是 MySQL 8.0.3+ 保留字，必须反引号。 */
    static final List<String> PLAN_SAVE_COLUMNS = List.of(
            "thread_id", "module", "tasks_json", "`cursor`", "replans", "updated_at");

    /** plan_snapshots 读取 SQL：{@code cursor} 反引号与 DDL/DML 保持一致。 */
    static final String PLAN_SELECT_SQL =
            "SELECT module, tasks_json, `cursor`, replans FROM plan_snapshots WHERE thread_id = ?";

    @Override
    public void savePlan(String threadId, String module, List<Map<String, Object>> tasks,
                         int cursor, int replans) {
        execute(replaceInto("plan_snapshots", PLAN_SAVE_COLUMNS.toArray(String[]::new)),
                threadId, module, writeTasksJson(tasks), cursor, replans, toSqlTs(epochNow()));
    }

    @Override
    public Map<String, Object> getPlan(String threadId) {
        List<Object[]> rows = fetchAll(PLAN_SELECT_SQL, threadId);
        if (rows.isEmpty()) {
            return null;
        }
        Object[] row = rows.get(0);
        // 载荷与 Python sql_base.get_plan 逐键一致：
        // {thread_id, module, tasks, cursor, replans}（不外露 updated_at）。
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("thread_id", threadId);
        out.put("module", str(row[0]));
        out.put("tasks", parseTasks(row[1]));
        out.put("cursor", toInt(row[2]));
        out.put("replans", toInt(row[3]));
        return out;
    }

    @Override
    public void deletePlan(String threadId) {
        execute("DELETE FROM plan_snapshots WHERE thread_id = ?", threadId);
    }

    // ── 会话消息树（message_nodes + tree_pointers；ADR-013 数据面） ────

    /** 一行 message_nodes 的列清单（读取顺序与 {@link #nodeFromRow} 对齐）。 */
    private static final String NODE_COLUMNS =
            "node_id, seq, thread_id, parent_id, msg_id, role, content, content_json,"
                    + " tool_calls_json, tool_call_id, name, status, attachments_json,"
                    + " label, starred, archived, created_at, deleted_at";

    private MessageNodeRecord nodeFromRow(Object[] row) {
        Double deletedAt = row[17] == null ? null : fromSqlTs(row[17]);
        return new MessageNodeRecord(
                str(row[0]),
                str(row[2]),
                row[3] == null ? null : str(row[3]),
                str(row[5]),
                str(row[6]),
                toInt(row[7]) != 0,
                str(row[8]),
                str(row[9]),
                str(row[10]),
                str(row[11]),
                str(row[12]),
                str(row[13]),
                toInt(row[14]) != 0,
                toInt(row[15]) != 0,
                fromSqlTs(row[16]),
                toInt(row[1]),
                deletedAt,
                str(row[4]));
    }

    @Override
    public int nextNodeSeq(String threadId) {
        List<Object[]> rows = fetchAll(
                "SELECT COALESCE(MAX(seq), 0) FROM message_nodes WHERE thread_id = ?", threadId);
        return toInt(rows.isEmpty() ? 0 : rows.get(0)[0]) + 1;
    }

    @Override
    public void appendNode(MessageNodeRecord node) {
        int seq = node.seq() > 0 ? node.seq() : nextNodeSeq(node.threadId());
        execute("INSERT INTO message_nodes (" + NODE_COLUMNS + ") VALUES ("
                        + "?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                node.nodeId(), seq, node.threadId(), node.parentId(), node.msgId(), node.role(),
                node.content(), node.contentJson() ? 1 : 0, node.toolCallsJson(),
                node.toolCallId(), node.name(), node.status(), node.attachmentsJson(),
                node.label(), node.starred() ? 1 : 0, node.archived() ? 1 : 0,
                toSqlTs(node.createdAt()),
                node.deletedAt() == null ? null : toSqlTs(node.deletedAt()));
    }

    @Override
    public MessageNodeRecord getNode(String threadId, String nodeId) {
        List<Object[]> rows = fetchAll(
                "SELECT " + NODE_COLUMNS + " FROM message_nodes"
                        + " WHERE thread_id = ? AND node_id = ?",
                threadId, nodeId);
        return rows.isEmpty() ? null : nodeFromRow(rows.get(0));
    }

    @Override
    public List<MessageNodeRecord> listNodes(String threadId, boolean includeDeleted) {
        StringBuilder sql = new StringBuilder("SELECT ").append(NODE_COLUMNS)
                .append(" FROM message_nodes WHERE thread_id = ?");
        if (!includeDeleted) {
            sql.append(" AND deleted_at IS NULL");
        }
        sql.append(" ORDER BY seq");
        List<Object[]> rows = fetchAll(sql.toString(), threadId);
        List<MessageNodeRecord> out = new ArrayList<>();
        for (Object[] row : rows) {
            out.add(nodeFromRow(row));
        }
        return out;
    }

    @Override
    public List<MessageNodeRecord> listNodes(String threadId, boolean includeDeleted,
                                             int afterSeq, int limit) {
        StringBuilder sql = new StringBuilder("SELECT ").append(NODE_COLUMNS)
                .append(" FROM message_nodes WHERE thread_id = ?");
        List<Object> params = new ArrayList<>();
        params.add(threadId);
        if (!includeDeleted) {
            sql.append(" AND deleted_at IS NULL");
        }
        if (afterSeq > 0) {
            sql.append(" AND seq > ?");
            params.add(afterSeq);
        }
        sql.append(" ORDER BY seq");
        if (limit > 0) {
            sql.append(" LIMIT ?");
            params.add(limit);
        }
        List<Object[]> rows = fetchAll(sql.toString(), params.toArray());
        List<MessageNodeRecord> out = new ArrayList<>();
        for (Object[] row : rows) {
            out.add(nodeFromRow(row));
        }
        return out;
    }

    @Override
    public boolean updateNodeMeta(String threadId, String nodeId, String label,
                                  Boolean starred, Boolean archived) {
        // 按需更新（对应 Python update_node_meta）：null 的字段不动。
        List<String> sets = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        if (label != null) {
            sets.add("label = ?");
            params.add(label.length() > 120 ? label.substring(0, 120) : label);
        }
        if (starred != null) {
            sets.add("starred = ?");
            params.add(starred ? 1 : 0);
        }
        if (archived != null) {
            sets.add("archived = ?");
            params.add(archived ? 1 : 0);
        }
        if (sets.isEmpty()) {
            return getNode(threadId, nodeId) != null;
        }
        params.add(threadId);
        params.add(nodeId);
        return execute("UPDATE message_nodes SET " + String.join(", ", sets)
                + " WHERE thread_id = ? AND node_id = ?", params.toArray()) > 0;
    }

    @Override
    public int setNodesDeleted(String threadId, List<String> nodeIds, boolean deleted) {
        if (nodeIds == null || nodeIds.isEmpty()) {
            return 0;
        }
        // IN 子句逐节点展开占位符（对应 Python 实现）。节点数受树规模约束
        // （一次删除的子树），分批执行兜底旧驱动的变量上限。
        int affected = 0;
        Object marker = deleted ? toSqlTs(epochNow()) : null;
        for (int from = 0; from < nodeIds.size(); from += 500) {
            List<String> batch = nodeIds.subList(from, Math.min(from + 500, nodeIds.size()));
            StringJoiner marks = new StringJoiner(", ");
            for (int i = 0; i < batch.size(); i++) {
                marks.add("?");
            }
            List<Object> params = new ArrayList<>();
            params.add(marker);
            params.add(threadId);
            params.addAll(batch);
            affected += execute("UPDATE message_nodes SET deleted_at = ?"
                    + " WHERE thread_id = ? AND node_id IN (" + marks + ")", params.toArray());
        }
        return affected;
    }

    @Override
    public boolean setCurrentNode(String threadId, String nodeId) {
        if (nodeId == null) {
            execute("DELETE FROM tree_pointers WHERE thread_id = ?", threadId);
            return true;
        }
        execute(replaceInto("tree_pointers", "thread_id", "current_node_id", "updated_at"),
                threadId, nodeId, toSqlTs(epochNow()));
        return true;
    }

    @Override
    public String getCurrentNode(String threadId) {
        List<Object[]> rows = fetchAll(
                "SELECT current_node_id FROM tree_pointers WHERE thread_id = ?", threadId);
        return rows.isEmpty() ? null : str(rows.get(0)[0]);
    }

    // ── outbox / task_idempotency（WP2 条目 23/24） ──────────────────

    @Override
    public void insertOutboxEvent(OutboxEvent event) {
        insertOutboxEventIgnore(event);
    }

    @Override
    public void insertOutboxEventIgnore(OutboxEvent event) {
        execute("INSERT IGNORE INTO outbox_events (event_id, event_type, payload_json, status, attempts, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?)",
                event.eventId(), event.eventType(), event.payloadJson(),
                event.status() == null ? "pending" : event.status(), event.attempts(),
                toSqlTs(event.createdAt()));
    }

    @Override
    public List<OutboxEvent> listPendingOutbox(int limit) {
        List<Object[]> rows = fetchAll(
                "SELECT event_id, event_type, payload_json, status, attempts, created_at, published_at"
                        + " FROM outbox_events WHERE status = 'pending'"
                        + " ORDER BY created_at ASC LIMIT ?", Math.max(1, limit));
        List<OutboxEvent> out = new ArrayList<>();
        for (Object[] row : rows) {
            out.add(new OutboxEvent(str(row[0]), str(row[1]), str(row[2]), str(row[3]),
                    toInt(row[4]), fromSqlTs(row[5]),
                    row[6] == null ? null : fromSqlTs(row[6])));
        }
        return out;
    }

    @Override
    public long countPendingOutboxEvents() {
        List<Object[]> rows = fetchAll(
                "SELECT COUNT(*) FROM outbox_events WHERE status = 'pending'");
        return rows.isEmpty() || rows.get(0)[0] == null ? 0L
                : ((Number) rows.get(0)[0]).longValue();
    }

    @Override
    public void markOutboxPublished(String eventId) {
        execute("UPDATE outbox_events SET status = 'published', published_at = ? WHERE event_id = ?",
                toSqlTs(epochNow()), eventId);
    }

    @Override
    public void incrementOutboxAttempts(String eventId) {
        execute("UPDATE outbox_events SET attempts = attempts + 1 WHERE event_id = ?", eventId);
    }

    @Override
    public boolean claimTaskIdempotency(String taskId) {
        return execute("INSERT IGNORE INTO task_idempotency (task_id, status, result_ref, created_at, updated_at)"
                + " VALUES (?, 'pending', '', ?, ?)",
                taskId, toSqlTs(epochNow()), toSqlTs(epochNow())) > 0;
    }

    @Override
    public void completeTaskIdempotency(String taskId, String status, String resultRef) {
        execute("UPDATE task_idempotency SET status = ?, result_ref = ?, updated_at = ? WHERE task_id = ?",
                status == null ? "done" : status, resultRef == null ? "" : resultRef,
                toSqlTs(epochNow()), taskId);
    }

    @Override
    public void releaseTaskIdempotency(String taskId) {
        execute("DELETE FROM task_idempotency WHERE task_id = ? AND status = 'pending'", taskId);
    }

    @Override
    public TaskIdempotency getTaskIdempotency(String taskId) {
        List<Object[]> rows = fetchAll(
                "SELECT task_id, status, result_ref, created_at, updated_at"
                        + " FROM task_idempotency WHERE task_id = ?", taskId);
        if (rows.isEmpty()) {
            return null;
        }
        Object[] row = rows.get(0);
        return new TaskIdempotency(str(row[0]), str(row[1]), str(row[2]),
                fromSqlTs(row[3]), fromSqlTs(row[4]));
    }

    @Override
    public void deleteNodesForThread(String threadId) {
        execute("DELETE FROM message_nodes WHERE thread_id = ?", threadId);
        execute("DELETE FROM tree_pointers WHERE thread_id = ?", threadId);
    }
}
