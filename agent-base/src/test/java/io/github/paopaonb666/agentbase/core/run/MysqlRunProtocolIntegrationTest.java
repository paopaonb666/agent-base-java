package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.config.Settings;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真 MySQL 8 集成测试（W4）：run_inputs 同事务落库/回读、listRunsByUser 键集
 * 分页与过滤、run_events 水位裁剪（tx.pruneRunEvents + events_pruned_before_seq）。
 */
class MysqlRunProtocolIntegrationTest {

    private Settings settings;
    private MysqlRunStore store;
    private RunService service;

    @BeforeEach
    void setUp() throws Exception {
        MysqlTestSupport.assumeAvailable();
        MysqlTestSupport.dropAll();
        MysqlTestSupport.ensureSchema();
        settings = MysqlTestSupport.settings();
        settings.run.maxActivePerUser = 0;
        store = new MysqlRunStore(settings.checkpointer);
        service = new RunService(store, settings);
    }

    private static long count(String sql, Object... params) throws SQLException {
        try (Connection conn = MysqlTestSupport.connect();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private RunRecord createWithInput(String userId, String threadId, String message) {
        try {
            MysqlTestSupport.seedThreadIndex("chat:" + threadId, userId, "chat");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        NewRunRequest req = new NewRunRequest(null, userId, "chat", "chat", "chat:" + threadId,
                RunKind.INVOKE, "chat", "main", null);
        return service.createRun(req, new RunInput(req.runId(), message,
                List.of("file-1", "file-2"), "node-parent", true));
    }

    @Test
    void runInputRoundTripsWithRunRowInSameTransaction() throws Exception {
        RunRecord run = createWithInput("u1", "t-input", "你好世界");
        RunInput input = store.findRunInput(run.runId()).orElseThrow();
        assertEquals(run.runId(), input.runId());
        assertEquals("你好世界", input.message());
        assertEquals(List.of("file-1", "file-2"), input.attachments());
        assertEquals("node-parent", input.parentNodeId());
        assertEquals(true, input.regenerate());
        assertEquals(1, count("SELECT COUNT(*) FROM run_inputs WHERE run_id = ?", run.runId()));
        // 无 input 的创建不写 run_inputs
        MysqlTestSupport.seedThreadIndex("chat:t-noinput", "u1", "chat");
        RunRecord plain = service.createRun(NewRunRequest.of("u1", "chat", "chat", "chat:t-noinput"));
        assertTrue(store.findRunInput(plain.runId()).isEmpty());
        assertEquals(0, count("SELECT COUNT(*) FROM run_inputs WHERE run_id = ?", plain.runId()));
    }

    @Test
    void listRunsByUserKeysetPaginationAndFilters() {
        List<String> created = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            created.add(createWithInput("u1", "t-list-" + i, "m" + i).runId());
        }
        createWithInput("u2", "t-other-user", "m");

        List<String> seen = new ArrayList<>();
        String before = null;
        for (int page = 0; page < 3; page++) {
            List<RunRecord> rows = store.listRunsByUser("u1", null, null, before, 2);
            for (RunRecord r : rows) {
                seen.add(r.runId());
            }
            if (rows.size() < 2) {
                break;
            }
            before = rows.get(rows.size() - 1).runId();
        }
        assertEquals(5, seen.size(), "分页应无重复无遗漏：" + seen);
        assertEquals(created.size(), new java.util.HashSet<>(seen).size());
        // 过滤 thread_id / status
        assertEquals(1, store.listRunsByUser("u1", "chat:t-list-2", null, null, 20).size());
        assertEquals(5, store.listRunsByUser("u1", null, "queued", null, 20).size());
        assertEquals(0, store.listRunsByUser("u1", null, "succeeded", null, 20).size());
        // 用户隔离
        List<RunRecord> other = store.listRunsByUser("u2", null, null, null, 20);
        assertEquals(1, other.size());
        assertEquals("u2", other.get(0).userId());
    }

    @Test
    void pruneRunEventsDeletesOldestAndAdvancesWatermark() {
        RunRecord created = createWithInput("u1", "t-prune", "m");
        RunClaim claim = service.claim(created.runId(), "worker-1");
        RunRecord run = claim.run();
        store.inTransaction(tx -> tx.appendEvents(run.runId(), run.leaseOwner(), run.leaseEpoch(),
                run.attempt(), List.of(
                        new RunEventDraft("delta", "{\"type\":\"delta\",\"content\":\"1\"}"),
                        new RunEventDraft("delta", "{\"type\":\"delta\",\"content\":\"2\"}"),
                        new RunEventDraft("delta", "{\"type\":\"delta\",\"content\":\"3\"}"),
                        new RunEventDraft("delta", "{\"type\":\"delta\",\"content\":\"4\"}"),
                        new RunEventDraft("delta", "{\"type\":\"delta\",\"content\":\"5\"}"))));
        Integer cutoff = store.inTransaction(tx -> {
            int pruned = tx.pruneRunEvents(run.runId(), 3);
            RunRecord current = tx.lockRun(run.runId());
            tx.updateRun(RunRecord.builder(current).eventsPrunedBeforeSeq(pruned).build());
            return pruned;
        });
        assertEquals(2, cutoff);
        RunRecord after = store.findRun(run.runId()).orElseThrow();
        assertEquals(2L, after.eventsPrunedBeforeSeq());
        assertEquals(5L, after.lastSeq());
        List<RunEventRecord> remaining = store.listEvents(run.runId(), 0, 10);
        assertEquals(List.of(3L, 4L, 5L), remaining.stream().map(RunEventRecord::seq).toList());
        // 再裁剪到 2 条 → 删除 seq=3，水位推进到 3
        Integer cutoff2 = store.inTransaction(tx -> tx.pruneRunEvents(run.runId(), 2));
        assertEquals(3, cutoff2);
        assertEquals(List.of(4L, 5L), store.listEvents(run.runId(), 0, 10).stream()
                .map(RunEventRecord::seq).toList());
        // 未超过 keep 不裁剪
        Integer cutoff3 = store.inTransaction(tx -> tx.pruneRunEvents(run.runId(), 5));
        assertEquals(0, cutoff3);
        assertEquals(Map.of(), Map.of());
    }
}
