package io.github.paopaonb666.agentbase.extensions.toollog;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import io.github.paopaonb666.agentbase.core.config.Settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具调用审计后端测试（roadmap #266 + #302 的测试网）：listForThread
 * 升序语义、memory 环形溢出与保留期删除。ADR-016 移除 SQLite 后端后，
 * 逻辑用例跑在 memory 后端；mysql 后端需要真实服务器，跳过不测（#307
 * 域的既有口径：mysql 侧行为对齐 Python 由集成环境覆盖）。
 */
class ToolCallLoggersTest {

    // ── 装配辅助 ─────────────────────────────────────────────────────

    private static Settings settings(String backend) {
        Settings s = new Settings();
        s.checkpointer.backend = backend;
        return s;
    }

    /**
     * 一条测试记录（errorText 随 status 走，成功为空串）。
     *
     * <p>历史注：rowToDict 对空 error_text 会 NPE（{@code Map.entry} 不容
     * null，#298 在 asDict 修过的同病、读回路径漏改）——该 bug 已修
     * （rowToDict 换 LinkedHashMap），成功记录读回恢复可测。
     */
    private static ToolCallRecord record(String callId, String threadId, String status) {
        return new ToolCallRecord(callId, "web_search", status, "{\"q\":\"x\"}",
                "结果-" + callId, status.equals("error") ? "boom" : "", 42,
                threadId, "chat", "req-" + callId);
    }

    private static List<String> callIds(List<Map<String, Object>> rows) {
        return rows.stream().map(r -> (String) r.get("call_id")).toList();
    }

    // ── 工厂分派 ─────────────────────────────────────────────────────

    @Test
    void factoryDispatchFollowsCheckpointerBackend() {
        assertNull(ToolCallLoggers.build(settings("redis"))); // 未知后端 → null
        assertNull(ToolCallLoggers.build(settings("sqlite"))); // 已移除后端 → null
        Settings disabled = settings("memory");
        disabled.toolkit.callLogEnabled = false;
        assertNull(ToolCallLoggers.build(disabled)); // 总开关关闭 → null
        assertTrue(ToolCallLoggers.build(settings("memory"))
                instanceof ToolCallLoggers.MemoryToolCallRecorder);
        assertTrue(ToolCallLoggers.build(settings("mysql"))
                instanceof ToolCallLoggers.MySqlToolCallRecorder);
    }

    // ── memory 后端：环形溢出与升序 ──────────────────────────────────

    @Test
    void memoryBackendKeepsInsertionOrderAndRingCap() {
        ToolCallLoggers.MemoryToolCallRecorder recorder = new ToolCallLoggers.MemoryToolCallRecorder();
        // 探针先入：环形容量是全局的（跨线程共享），探针最终被挤出——
        // 顺带验证环形不做线程隔离。
        recorder.record(record("other", "t-other", "ok"));
        // 灌入 1050 条：环形 1000 挤掉最老的 50 条，剩余仍时间升序。
        for (int i = 0; i < ToolCallRecord.MEMORY_MAX_RECORDS + 50; i++) {
            recorder.record(record("c-" + i, "t-ring", "ok"));
        }

        List<Map<String, Object>> rows = recorder.listForThread("t-ring", Integer.MAX_VALUE);
        assertEquals(ToolCallRecord.MEMORY_MAX_RECORDS, rows.size());
        assertEquals("c-50", rows.get(0).get("call_id"));
        assertEquals("c-" + (ToolCallRecord.MEMORY_MAX_RECORDS + 49),
                rows.get(rows.size() - 1).get("call_id"));
        // limit 语义：最近 N 条且仍升序。
        assertEquals(List.of("c-" + (ToolCallRecord.MEMORY_MAX_RECORDS + 48),
                        "c-" + (ToolCallRecord.MEMORY_MAX_RECORDS + 49)),
                callIds(recorder.listForThread("t-ring", 2)));
        // 探针已被环形挤出（全局容量）。
        assertTrue(recorder.listForThread("t-other", 10).isEmpty());
    }

    @Test
    void memoryBackendListsAscendingWithLimitAndThreadIsolation() {
        ToolCallLoggers.MemoryToolCallRecorder recorder = new ToolCallLoggers.MemoryToolCallRecorder();
        recorder.record(record("a", "t1", "error"));
        recorder.record(record("b", "t1", "error"));
        recorder.record(record("c", "t1", "error"));
        recorder.record(record("d", "t2", "error"));

        assertEquals(List.of("a", "b", "c"), callIds(recorder.listForThread("t1", 10)));
        assertEquals(List.of("b", "c"), callIds(recorder.listForThread("t1", 2)));
        List<Map<String, Object>> t2 = recorder.listForThread("t2", 10);
        assertEquals(List.of("d"), callIds(t2));
        assertEquals("error", t2.get(0).get("status"));
        assertEquals("boom", t2.get(0).get("error"));
        assertEquals("结果-d", t2.get(0).get("result"));
    }

    @Test
    void memoryOkRecordReadsBackWithNullError() {
        ToolCallLoggers.MemoryToolCallRecorder recorder = new ToolCallLoggers.MemoryToolCallRecorder();
        recorder.record(record("ok-1", "t-ok", "ok"));
        List<Map<String, Object>> rows = recorder.listForThread("t-ok", 10);
        assertEquals(1, rows.size());
        assertEquals("ok", rows.get(0).get("status"));
        assertNull(rows.get(0).get("error"), "成功记录 error 应为 null");
        assertEquals("结果-ok-1", rows.get(0).get("result"));
        assertEquals("req-ok-1", rows.get(0).get("request_id"));
    }

    // ── 保留期清理：deleteOlderThan（WP2 条目 19） ────────────────────

    @Test
    void memoryDeleteOlderThanRemovesOnlyExpiredRecords() {
        ToolCallLoggers.MemoryToolCallRecorder recorder =
                new ToolCallLoggers.MemoryToolCallRecorder();
        ToolCallRecord old = new ToolCallRecord("old", "web_search", "ok", "{}", "r", "",
                1, "t-del", "chat", "req-old", 100_000L);
        ToolCallRecord fresh = new ToolCallRecord("new", "web_search", "ok", "{}", "r", "",
                1, "t-del", "chat", "req-new", 200_000L);
        recorder.record(old);
        recorder.record(fresh);
        assertEquals(1, recorder.deleteOlderThan(150.0));
        assertEquals(List.of("new"), callIds(recorder.listForThread("t-del", 10)));
        assertEquals(0, recorder.deleteOlderThan(50.0));
    }
}
