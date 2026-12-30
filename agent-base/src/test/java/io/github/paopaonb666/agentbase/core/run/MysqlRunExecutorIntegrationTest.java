package io.github.paopaonb666.agentbase.core.run;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphBuilder;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.MysqlCheckpointer;
import io.github.paopaonb666.agentbase.core.graph.PauseForApprovalException;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真 MySQL 8 集成测试（W2 DoD T0/T1/T15/T18/T19）：游标落库、多轮/审批
 * 恢复、接管与租约栅栏（僵尸 worker）、finish 原子计量、Finalizer 幂等补跑、
 * 心跳分类（DB 抖动 vs 0 行易主）。
 */
class MysqlRunExecutorIntegrationTest {

    private Settings settings;
    private MysqlRunStore store;
    private RunService service;
    private RunExecutor executor;
    private MysqlCheckpointer checkpointer;

    @BeforeEach
    void setUp() throws Exception {
        MysqlTestSupport.assumeAvailable();
        MysqlTestSupport.dropAll();
        MysqlTestSupport.ensureSchema();
        settings = MysqlTestSupport.settings();
        store = new MysqlRunStore(settings.checkpointer);
        service = new RunService(store, settings);
        executor = new RunExecutor(store, service, settings);
        checkpointer = new MysqlCheckpointer(settings.checkpointer);
        checkpointer.init();
    }

    private RunClaim createAndClaim(String userId, String threadId, String owner) {
        RunRecord run = service.createRun(NewRunRequest.of(userId, "chat", "chat", threadId));
        return service.claim(run.runId(), owner);
    }

    private static GraphState userInput(String text) {
        return new GraphState(List.of(UserMessage.from(text)), Map.of());
    }

    private static long count(String sql, Object... params) throws SQLException {
        return MysqlTestSupport.queryLong(sql, params);
    }

    private static String string(String sql, Object... params) throws SQLException {
        try (Connection conn = MysqlTestSupport.connect();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static String cursorRunId(String threadId) throws SQLException {
        return string("SELECT JSON_UNQUOTE(JSON_EXTRACT(state_json, '$.extra.__run_cursor.run_id'))"
                + " FROM ab_thread_states WHERE thread_id = ?", threadId);
    }

    private static void exec(String sql, Object... params) throws SQLException {
        try (Connection conn = MysqlTestSupport.connect();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            ps.executeUpdate();
        }
    }

    private CompiledGraph chatGraph(String threadId, AtomicInteger calls, AtomicInteger tools) {
        return GraphBuilder.begin()
                .addNode("chat", (state, ctx) -> {
                    if (state.messages().stream().anyMatch(m -> m instanceof UserMessage u
                            && u.singleText().contains("pause"))) {
                        throw new PauseForApprovalException("tools", "need approval");
                    }
                    int n = calls.incrementAndGet();
                    ctx.emitDelta("回");
                    ctx.emitDelta("答" + n);
                    ctx.runContext().ledger().record(UsageRecordDraft.run(
                            ctx.runContext().runId(), "u1", "chat", threadId,
                            "main", "mock", 10, 5, 20, true, 0, null));
                    return Map.of(GraphState.MESSAGES, List.of(AiMessage.from("reply-" + n)));
                })
                .addNode("tools", (state, ctx) -> {
                    tools.incrementAndGet();
                    ctx.emitDelta("tool-ok");
                    return Map.of(GraphState.MESSAGES, List.of(AiMessage.from("tool done")));
                })
                .addConditionalEdges("chat", state -> GraphBuilder.END)
                .entry("chat")
                .addEdge("tools", GraphBuilder.END)
                .compile(checkpointer, "chat");
    }

    @Test
    void t0MultiTurnAndPauseResumePersistCursorAndResumeNode() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger tools = new AtomicInteger();
        CompiledGraph graph = chatGraph("chat:t1", calls, tools);

        for (int turn = 1; turn <= 3; turn++) {
            RunClaim claim = createAndClaim("u1", "chat:t1", "w" + turn);
            RunRecord done = executor.execute(claim, graph, userInput("hi-" + turn), 25, null);
            String runId = claim.run().runId();
            assertEquals(RunStatus.SUCCEEDED, done.status());
            assertEquals("done", done.outcome());
            assertEquals(1, done.llmCalls(), "每轮 llm_calls > 0");
            assertEquals(10, done.promptTokens());
            assertEquals(5, done.completionTokens());
            assertEquals(runId, cursorRunId("chat:t1"), "提交后 cursor.run_id == 当前 run_id");
            assertTrue(count("SELECT COUNT(*) FROM run_events WHERE run_id = ? AND event_type = 'delta'"
                    + " AND JSON_UNQUOTE(JSON_EXTRACT(event_json, '$.content')) LIKE '%答%'", runId) > 0,
                    "真实 delta 落库");
            assertEquals(1, count("SELECT attempt FROM run_events WHERE run_id = ? AND event_type = 'delta'"
                    + " LIMIT 1", runId));
        }
        assertEquals(3, calls.get());

        RunClaim pauseClaim = createAndClaim("u1", "chat:t1", "w-pause");
        RunRecord paused = executor.execute(pauseClaim, graph, userInput("please pause"), 25, null);
        assertEquals(RunStatus.PAUSED, paused.status());
        assertEquals("paused", paused.outcome());
        assertEquals(pauseClaim.run().runId(), cursorRunId("chat:t1"));
        assertEquals("tools", string("SELECT JSON_UNQUOTE(JSON_EXTRACT(state_json,"
                + " '$.extra.__run_cursor.next')) FROM ab_thread_states WHERE thread_id = 'chat:t1'"));
        assertEquals(0, tools.get());

        ResumeResult resumed = service.resume(paused.runId());
        assertTrue(resumed.createdNewRun());
        RunClaim resumedClaim = service.claim(resumed.run().runId(), "w-resume");
        RunRecord finished = executor.execute(resumedClaim, graph, new GraphState(), 25, null);
        assertEquals(RunStatus.SUCCEEDED, finished.status());
        assertEquals(1, tools.get());
        assertEquals(resumed.run().runId(), cursorRunId("chat:t1"));
        assertEquals("run", string("SELECT event_type FROM run_events WHERE run_id = ? ORDER BY seq LIMIT 1",
                resumed.run().runId()));
        String firstStep = string("SELECT event_json FROM run_events WHERE run_id = ?"
                + " AND event_type = 'step' ORDER BY seq LIMIT 1", resumed.run().runId());
        assertNotNull(firstStep);
        assertTrue(firstStep.contains("\"name\":\"tools\""),
                "resume 新 run 首个 step 必须名为 resume_node（tools），实际：" + firstStep);
        assertEquals(0, count("SELECT COUNT(*) FROM ab_thread_states WHERE thread_id = 'chat:t1'"
                + " AND state_json LIKE '%pending_approval%'"));
    }

    @Test
    void t1AndT15TakeoverFencesZombieWorkerBeforeToolAndWrites() throws Exception {
        RunClaim workerA = createAndClaim("u1", "chat:t1", "worker-A");
        String runId = workerA.run().runId();
        AtomicInteger toolCalls = new AtomicInteger();
        CountDownLatch inNode = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompiledGraph graphA = GraphBuilder.begin()
                .addNode("chat", (state, ctx) -> {
                    inNode.countDown();
                    try {
                        if (!release.await(15, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("zombie release timeout");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                    ctx.leaseGuard().assertHeld();
                    toolCalls.incrementAndGet();
                    return Map.of(GraphState.MESSAGES, List.of(AiMessage.from("A")));
                })
                .entry("chat")
                .addEdge("chat", GraphBuilder.END)
                .compile(checkpointer, "chat");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<RunRecord> zombie = pool.submit(
                    () -> executor.execute(workerA, graphA, userInput("hi"), 25, null));
            assertTrue(inNode.await(15, TimeUnit.SECONDS), "worker A 已停在工具调用前");
            long eventsAfterCommit0 = count("SELECT COUNT(*) FROM run_events WHERE run_id = ?", runId);
            assertEquals(1, eventsAfterCommit0, "A 只提交了 #0 run 事件");

            exec("UPDATE runs SET status = 'queued', lease_owner = NULL, lease_expires_at = NULL,"
                    + " queued_at = NOW(6) WHERE run_id = ? AND lease_epoch = 1", runId);
            RunClaim workerB = service.claim(runId, "worker-B");
            assertNotNull(workerB);
            assertEquals(2, workerB.run().attempt());
            assertEquals(2, workerB.run().leaseEpoch());
            assertTrue(store.isLeaseHeld(workerB.lease()));
            assertFalse(store.isLeaseHeld(workerA.lease()));

            CompiledGraph graphB = GraphBuilder.begin()
                    .addNode("chat", (state, ctx) -> {
                        toolCalls.incrementAndGet();
                        ctx.emitDelta("B");
                        return Map.of(GraphState.MESSAGES, List.of(AiMessage.from("B")));
                    })
                    .entry("chat")
                    .addEdge("chat", GraphBuilder.END)
                    .compile(checkpointer, "chat");
            RunRecord finishedByB = executor.execute(workerB, graphB, new GraphState(), 25, null);
            assertEquals(RunStatus.SUCCEEDED, finishedByB.status());
            assertEquals(1, toolCalls.get(), "B 正常完成工具调用");
            long eventsAfterB = count("SELECT COUNT(*) FROM run_events WHERE run_id = ?", runId);

            DbLeaseGuard guardA = new DbLeaseGuard(store, workerA.lease());
            assertThrows(RunLeaseLostException.class, guardA::assertHeld);
            assertFalse(store.isLeaseHeld(workerA.lease()));
            assertFalse(store.isLeaseHeld(workerB.lease()), "B 已 finish，租约释放");

            HeartbeatLoop staleHeartbeat = new HeartbeatLoop(store, workerA.lease(), 60, 1,
                    () -> { }, () -> { });
            assertEquals(HeartbeatLoop.TickResult.LOST, staleHeartbeat.tick(), "0 行 = 立即自弃");
            assertTrue(staleHeartbeat.aborted());

            RunCommitter staleCommitter = new RunCommitter(store, checkpointer, workerA.lease(), 60);
            GraphState staleState = new GraphState();
            assertThrows(RunLeaseLostException.class, () -> staleCommitter.commitNode(
                    staleState, new RunCursor(1, runId, 1, 1, "chat", true),
                    List.of(new RunEventDraft("delta", "{\"type\":\"delta\",\"content\":\"late\"}"))));
            assertThrows(RunLeaseLostException.class, () -> staleCommitter.commit0(
                    new GraphState(), new RunCursor(1, runId, 1, 1, "chat", true), 1));
            assertThrows(RunLeaseLostException.class, () -> service.finish(workerA.lease(),
                    Events.RunTermination.DONE, null, "late", new UsageLedger()));
            assertEquals(eventsAfterB, count("SELECT COUNT(*) FROM run_events WHERE run_id = ?", runId),
                    "A 迟到提交 0 行被接受");
            assertEquals("succeeded", string("SELECT status FROM runs WHERE run_id = ?", runId));
            assertEquals(2, count("SELECT attempt FROM runs WHERE run_id = ?", runId));
            assertEquals(2, count("SELECT lease_epoch FROM runs WHERE run_id = ?", runId));

            release.countDown();
            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> zombie.get(15, TimeUnit.SECONDS));
            assertTrue(ex.getCause() instanceof RunLeaseLostException,
                    "A 恢复后首次 LeaseGuard 失败，实际：" + ex.getCause());
            assertEquals(1, toolCalls.get(), "A 未再发出任何工具调用（外部计数仅 B 的 1 次）");
            assertEquals(eventsAfterB, count("SELECT COUNT(*) FROM run_events WHERE run_id = ?", runId));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void t18FinishAtomicallyPersistsUsageAndFinalizerIsIdempotentAcrossInstances() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger tools = new AtomicInteger();
        CompiledGraph graph = chatGraph("chat:t1", calls, tools);
        AtomicInteger treeTail = new AtomicInteger();
        AtomicInteger capture = new AtomicInteger();
        AtomicInteger compaction = new AtomicInteger();
        RunFinalizer finalizer = new RunFinalizer(store,
                r -> treeTail.incrementAndGet(),
                r -> capture.incrementAndGet(),
                r -> compaction.incrementAndGet());
        RunExecutor withFinalizer = new RunExecutor(store, service, settings, finalizer);

        RunClaim claim = createAndClaim("u1", "chat:t1", "w1");
        RunRecord done = withFinalizer.execute(claim, graph, userInput("hi"), 25, null);
        String runId = claim.run().runId();
        assertEquals(RunStatus.SUCCEEDED, done.status());
        assertEquals(10, count("SELECT prompt_tokens FROM runs WHERE run_id = ?", runId));
        assertEquals(5, count("SELECT completion_tokens FROM runs WHERE run_id = ?", runId));
        assertEquals(1, count("SELECT llm_calls FROM runs WHERE run_id = ?", runId));
        assertEquals(10, count("SELECT COALESCE(SUM(prompt_tokens), 0) FROM usage_records"
                + " WHERE run_id = ? AND source = 'run'", runId));
        assertEquals(5, count("SELECT COALESCE(SUM(completion_tokens), 0) FROM usage_records"
                + " WHERE run_id = ? AND source = 'run'", runId));
        assertEquals(1, count("SELECT COUNT(*) FROM usage_records WHERE run_id = ? AND attempt = 1"
                + " AND source = 'run' AND ok = 1 AND duration_ms = 20", runId));
        assertEquals(1, count("SELECT COUNT(*) FROM run_events WHERE run_id = ? AND event_type = 'done'", runId));
        assertEquals(1, treeTail.get());
        assertEquals(1, capture.get());
        assertEquals(1, compaction.get());
        assertNotNull(string("SELECT finalized_at FROM runs WHERE run_id = ?", runId));

        // 模拟 finish COMMIT 后、Finalizer 前进程被杀：另一实例补跑
        RunClaim claim2 = createAndClaim("u1", "chat:t2", "w1");
        RunExecutor withoutFinalizer = new RunExecutor(store, service, settings);
        RunRecord finished = withoutFinalizer.execute(claim2, graph, userInput("hi"), 25, null);
        String runId2 = claim2.run().runId();
        assertEquals(RunStatus.SUCCEEDED, finished.status());
        assertEquals(null, string("SELECT finalized_at FROM runs WHERE run_id = ?", runId2));
        assertEquals(10, count("SELECT prompt_tokens FROM runs WHERE run_id = ?", runId2));
        assertEquals(10, count("SELECT COALESCE(SUM(prompt_tokens), 0) FROM usage_records"
                + " WHERE run_id = ? AND source = 'run'", runId2),
                "finish COMMIT 后、Finalizer 前明细已与汇总相等（同一事务原子落库）");
        assertEquals(5, count("SELECT COALESCE(SUM(completion_tokens), 0) FROM usage_records"
                + " WHERE run_id = ? AND source = 'run'", runId2));
        AtomicInteger tail2 = new AtomicInteger();
        RunFinalizer otherInstance = new RunFinalizer(store, r -> tail2.incrementAndGet(), null, null);
        assertTrue(otherInstance.finalizeRun(runId2));
        assertFalse(otherInstance.finalizeRun(runId2));
        assertEquals(1, tail2.get(), "另一实例补跑 Finalizer 树尾只出现一次");
        assertNotNull(string("SELECT finalized_at FROM runs WHERE run_id = ?", runId2));
        assertEquals(10, count("SELECT COALESCE(SUM(prompt_tokens), 0) FROM usage_records"
                + " WHERE run_id = ? AND source = 'run'", runId2));
        assertEquals(10, count("SELECT prompt_tokens FROM runs WHERE run_id = ?", runId2));

        // 失败重试两次：汇总 = 两 attempt 之和，attempt 列可区分
        settings.run.maxAttempts = 2;
        RunRecord retryRun = service.createRun(NewRunRequest.of("u1", "chat", "chat", "chat:t3"));
        RunClaim attempt1 = service.claim(retryRun.runId(), "w1");
        UsageLedger ledger1 = new UsageLedger();
        ledger1.record(UsageRecordDraft.run(retryRun.runId(), "u1", "chat", "chat:t3",
                "main", "mock-a", 10, 5, 100, true, 0, null));
        RunRecord queued = service.finish(attempt1.lease(), Events.RunTermination.FAILED,
                null, "first", ledger1);
        assertEquals(RunStatus.QUEUED, queued.status());
        assertEquals(10, queued.promptTokens());
        RunClaim attempt2 = service.claim(retryRun.runId(), "w2");
        UsageLedger ledger2 = new UsageLedger();
        ledger2.record(UsageRecordDraft.run(retryRun.runId(), "u1", "chat", "chat:t3",
                "main", "mock-b", 3, 2, 50, false, 1, "timeout"));
        RunRecord failed = service.finish(attempt2.lease(), Events.RunTermination.FAILED,
                null, "second", ledger2);
        assertEquals(RunStatus.FAILED, failed.status());
        assertEquals(13, failed.promptTokens());
        assertEquals(7, failed.completionTokens());
        assertEquals(2, failed.llmCalls());
        assertEquals(13, count("SELECT COALESCE(SUM(prompt_tokens), 0) FROM usage_records"
                + " WHERE run_id = ? AND source = 'run'", retryRun.runId()));
        assertEquals(7, count("SELECT COALESCE(SUM(completion_tokens), 0) FROM usage_records"
                + " WHERE run_id = ? AND source = 'run'", retryRun.runId()));
        assertEquals(2, count("SELECT COUNT(DISTINCT attempt) FROM usage_records WHERE run_id = ?",
                retryRun.runId()));
        assertEquals(1, count("SELECT COUNT(*) FROM usage_records WHERE run_id = ? AND attempt = 1",
                retryRun.runId()));
        assertEquals(1, count("SELECT COUNT(*) FROM usage_records WHERE run_id = ? AND attempt = 2"
                + " AND ok = 0 AND error_kind = 'timeout' AND fallback_index = 1", retryRun.runId()));
        assertTrue(count("SELECT COUNT(*) FROM run_events WHERE run_id = ? AND event_type = 'error'",
                retryRun.runId()) >= 1);
        assertTrue(count("SELECT COUNT(*) FROM run_events WHERE run_id = ? AND event_type = 'done'",
                retryRun.runId()) >= 1);
    }

    @Test
    void t19HeartbeatClassifiesJitterVsZeroRowsTakeover() throws Exception {
        RunClaim claim = createAndClaim("u1", "chat:t1", "worker-1");
        String runId = claim.run().runId();
        RunLease lease = claim.lease();
        AtomicInteger lost = new AtomicInteger();
        AtomicInteger unreachable = new AtomicInteger();
        AtomicBoolean faulty = new AtomicBoolean(false);
        HeartbeatLoop loop = new HeartbeatLoop(lease, 60, 1,
                (l, s) -> {
                    if (faulty.get()) {
                        throw new IllegalStateException("db unreachable");
                    }
                    return store.heartbeat(l, s);
                }, lost::incrementAndGet, unreachable::incrementAndGet);
        try {
            assertEquals(HeartbeatLoop.TickResult.OK, loop.tick());
            assertTrue(count("SELECT COUNT(*) FROM runs WHERE run_id = ? AND lease_expires_at >"
                    + " DATE_ADD(NOW(6), INTERVAL 50 SECOND)", runId) == 1, "心跳续约租约");
            assertTrue(store.isLeaseHeld(lease));

            faulty.set(true);
            for (int i = 0; i < 5; i++) {
                assertEquals(HeartbeatLoop.TickResult.TRANSIENT, loop.tick());
            }
            assertFalse(loop.aborted(), "DB 抖动未到本地租约临界不放弃");
            assertEquals(0, lost.get());
            assertEquals(0, unreachable.get());

            faulty.set(false);
            assertEquals(HeartbeatLoop.TickResult.OK, loop.tick());
            assertTrue(count("SELECT COUNT(*) FROM runs WHERE run_id = ? AND lease_expires_at >"
                    + " DATE_ADD(NOW(6), INTERVAL 50 SECOND)", runId) == 1, "DB 恢复后续约");

            exec("UPDATE runs SET lease_owner = 'other-worker', lease_epoch = lease_epoch + 1"
                    + " WHERE run_id = ?", runId);
            assertEquals(HeartbeatLoop.TickResult.LOST, loop.tick(), "0 行 = 确定易主立即自弃");
            assertTrue(loop.aborted());
            assertEquals(1, lost.get());
            assertFalse(store.isLeaseHeld(lease));
            assertEquals(HeartbeatLoop.TickResult.LOST, loop.tick());
            assertEquals(1, lost.get(), "自弃回调只触发一次");
        } finally {
            loop.close();
        }

        RunClaim claim2 = createAndClaim("u1", "chat:t2", "worker-2");
        HeartbeatLoop critical = new HeartbeatLoop(claim2.lease(), 60, 1,
                (l, s) -> {
                    throw new IllegalStateException("db unreachable");
                }, () -> { }, unreachable::incrementAndGet);
        try {
            assertEquals(HeartbeatLoop.TickResult.TRANSIENT, critical.tick());
            critical.ageLastRenewalSeconds(60);
            assertEquals(HeartbeatLoop.TickResult.UNREACHABLE, critical.tick());
            assertTrue(critical.aborted());
            assertEquals(1, unreachable.get());
        } finally {
            critical.close();
        }
    }
}
