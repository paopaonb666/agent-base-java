package io.github.paopaonb666.agentbase.core.run;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphBuilder;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.MysqlCheckpointer;
import io.github.paopaonb666.agentbase.core.storage.MysqlCoreStore;
import io.github.paopaonb666.agentbase.entrypoints.worker.RunWorker;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真 MySQL 8 集成测试（W3 DoD T2/T17/T20/T21）：outbox 两阶段 relay/退避/dead/
 * inflight 自愈、stale queued 重发、drain 优雅让出 attempt 净不变并从 cursor 续跑、
 * 线程删除墓碑取消 run 与迟到提交拒绝、reaper/interrupted TTL/保留期/Finalizer 补跑。
 */
class MysqlRunQueueIntegrationTest {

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
        RunHealth.reset();
        settings = MysqlTestSupport.settings();
        store = new MysqlRunStore(settings.checkpointer);
        service = new RunService(store, settings);
        executor = new RunExecutor(store, service, settings);
        checkpointer = new MysqlCheckpointer(settings.checkpointer);
        checkpointer.init();
    }

    @AfterEach
    void tearDown() {
        RunHealth.reset();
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

    private static void exec(String sql, Object... params) throws SQLException {
        try (Connection conn = MysqlTestSupport.connect();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            ps.executeUpdate();
        }
    }

    private RunRecord seedAndCreate(String userId, String threadId) throws SQLException {
        MysqlTestSupport.seedThreadIndex(threadId, userId, "chat");
        return service.createRun(NewRunRequest.of(userId, "chat", "chat", threadId));
    }

    private static GraphState userInput(String text) {
        return new GraphState(List.of(UserMessage.from(text)), Map.of());
    }

    @Test
    void t17OutboxTwoPhaseBackoffDeadInflightRecoveryAndStaleQueuedResend() throws Exception {
        settings.run.maxActivePerUser = 0;
        RunRecord first = seedAndCreate("u1", "chat:t1");
        String firstEvent = RunDispatch.eventId(first.runId(), 1);
        List<String> delivered = new ArrayList<>();
        RunOutboxRelay relay = new RunOutboxRelay(store, e -> delivered.add(e.eventId()),
                "relay-1", 10);
        assertEquals(1, relay.relayOnce());
        assertEquals(List.of(firstEvent), delivered);
        assertEquals("published", string("SELECT status FROM outbox_events WHERE event_id = ?",
                firstEvent));
        assertNotNull(string("SELECT published_at FROM outbox_events WHERE event_id = ?",
                firstEvent));

        RunRecord second = seedAndCreate("u1", "chat:t2");
        String secondEvent = RunDispatch.eventId(second.runId(), 1);
        AtomicInteger failingCalls = new AtomicInteger();
        RunOutboxRelay failingRelay = new RunOutboxRelay(store, e -> {
            failingCalls.incrementAndGet();
            throw new IllegalStateException("broker down");
        }, "relay-2", 10);
        assertEquals(0, failingRelay.relayOnce());
        assertEquals(0, failingRelay.relayOnce(), "available_at 退避期内不重试");
        assertEquals(1, failingCalls.get());
        assertEquals("pending", string("SELECT status FROM outbox_events WHERE event_id = ?",
                secondEvent));
        assertEquals(1, count("SELECT attempts FROM outbox_events WHERE event_id = ?", secondEvent));
        assertEquals(1, count("SELECT COUNT(*) FROM outbox_events WHERE event_id = ?"
                + " AND available_at > NOW(6)", secondEvent));
        for (int attempt = 2; attempt <= 20; attempt++) {
            exec("UPDATE outbox_events SET available_at = DATE_SUB(NOW(6), INTERVAL 1 SECOND)"
                    + " WHERE event_id = ?", secondEvent);
            assertEquals(0, failingRelay.relayOnce());
        }
        assertEquals("dead", string("SELECT status FROM outbox_events WHERE event_id = ?",
                secondEvent));
        assertEquals(20, count("SELECT attempts FROM outbox_events WHERE event_id = ?", secondEvent));
        assertEquals(1, store.outboxStats().dead());
        assertEquals(0, failingRelay.relayOnce(), "dead 不再领取");
        assertEquals(20, failingCalls.get());

        RunRecord third = seedAndCreate("u1", "chat:t3");
        String thirdEvent = RunDispatch.eventId(third.runId(), 1);
        List<RunOutboxEvent> claimed = store.claimOutboxBatch("dead-relay", 10);
        assertEquals(1, claimed.size());
        assertEquals(thirdEvent, claimed.get(0).eventId());
        assertEquals("dead-relay", string("SELECT claimed_by FROM outbox_events WHERE event_id = ?",
                thirdEvent), "领取时落 claimed_by");
        assertNotNull(string("SELECT claimed_at FROM outbox_events WHERE event_id = ?", thirdEvent),
                "领取时落 claimed_at");
        assertEquals(0, store.claimOutboxBatch("other-relay", 10).size(),
                "inflight 行不可被其他 relay 重复领取");
        exec("UPDATE outbox_events SET claimed_at = DATE_SUB(NOW(6), INTERVAL 130 SECOND)"
                + " WHERE event_id = ?", thirdEvent);
        assertEquals(1, store.resetStaleOutboxInflight(120));
        assertEquals("pending", string("SELECT status FROM outbox_events WHERE event_id = ?",
                thirdEvent));
        assertNull(string("SELECT claimed_by FROM outbox_events WHERE event_id = ?", thirdEvent));
        assertNull(string("SELECT claimed_at FROM outbox_events WHERE event_id = ?", thirdEvent));
        assertEquals(1, relay.relayOnce());
        assertTrue(delivered.contains(thirdEvent));

        RunRecord stale = seedAndCreate("u1", "chat:t4");
        RunRecord fresh = seedAndCreate("u1", "chat:t5");
        exec("UPDATE runs SET queued_at = DATE_SUB(NOW(6), INTERVAL 120 SECOND)"
                + " WHERE run_id = ?", stale.runId());
        RunMaintenance maintenance = new RunMaintenance(store, service, null, settings, true);
        RunMaintenance.Result result = maintenance.runOnce();
        assertEquals(1, result.staleQueuedRequeued());
        assertEquals(2, count("SELECT dispatch_seq FROM runs WHERE run_id = ?", stale.runId()));
        assertEquals(1, count("SELECT dispatch_seq FROM runs WHERE run_id = ?", fresh.runId()));
        assertEquals(1, count("SELECT COUNT(*) FROM outbox_events WHERE event_id = ?",
                RunDispatch.eventId(stale.runId(), 2)));
        assertEquals(1, count("SELECT COUNT(*) FROM outbox_events WHERE event_id = ?",
                RunDispatch.eventId(fresh.runId(), 1)));
        List<RunOutboxEvent> all = store.listOutboxEvents();
        assertEquals(all.size(), all.stream().map(RunOutboxEvent::eventId).distinct().count(),
                "每个 outbox event_id 唯一");
    }

    @Test
    void t2T20DrainYieldsAttemptUnchangedAndNewWorkerResumesFromCursor() throws Exception {
        AtomicInteger firstCalls = new AtomicInteger();
        AtomicInteger secondCalls = new AtomicInteger();
        AtomicBoolean block = new AtomicBoolean(true);
        CountDownLatch inSecond = new CountDownLatch(1);
        CompiledGraph graph = GraphBuilder.begin()
                .addNode("first", (state, ctx) -> {
                    firstCalls.incrementAndGet();
                    return Map.of(GraphState.MESSAGES, List.of(AiMessage.from("first")));
                })
                .addNode("second", (state, ctx) -> {
                    if (block.get()) {
                        inSecond.countDown();
                        try {
                            Thread.sleep(30_000);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("tool interrupted");
                        }
                    }
                    secondCalls.incrementAndGet();
                    ctx.emitDelta("resumed");
                    return Map.of(GraphState.MESSAGES, List.of(AiMessage.from("second")));
                })
                .entry("first")
                .addEdge("first", "second")
                .addEdge("second", GraphBuilder.END)
                .compile(checkpointer, "chat");
        AgentRuntime runtime = Mockito.mock(AgentRuntime.class);
        Mockito.when(runtime.settings()).thenReturn(settings);
        Mockito.when(runtime.graph("chat")).thenReturn(graph);

        RunRecord run = seedAndCreate("u1", "chat:t1");
        String runId = run.runId();
        RunWorker workerA = new RunWorker(settings, runtime, service, executor,
                r -> userInput("hi"), "worker-A");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> resultA = pool.submit(() -> workerA.handleRun(runId));
            assertTrue(inSecond.await(15, TimeUnit.SECONDS));
            assertEquals("second", string("SELECT JSON_UNQUOTE(JSON_EXTRACT(state_json,"
                    + " '$.extra.__run_cursor.next')) FROM ab_thread_states WHERE thread_id = ?",
                    "chat:t1"));
            int yielded = workerA.drainAndStop(1);
            assertEquals(1, yielded);
            assertFalse(resultA.get(15, TimeUnit.SECONDS));
            assertEquals("queued", string("SELECT status FROM runs WHERE run_id = ?", runId));
            assertEquals(0, count("SELECT attempt FROM runs WHERE run_id = ?", runId),
                    "优雅让出不消耗 attempt");
            assertEquals(2, count("SELECT dispatch_seq FROM runs WHERE run_id = ?", runId));
            assertNull(string("SELECT lease_owner FROM runs WHERE run_id = ?", runId));
            assertEquals(1, count("SELECT COUNT(*) FROM outbox_events WHERE event_id = ?",
                    RunDispatch.eventId(runId, 2)));
            assertEquals(1, firstCalls.get());
            assertEquals(0, secondCalls.get(), "被中断的旧工具未完成");
            assertNull(string("SELECT ended_at FROM runs WHERE run_id = ?", runId));
        } finally {
            pool.shutdownNow();
        }

        block.set(false);
        RunWorker workerB = new RunWorker(settings, runtime, service, executor,
                r -> new GraphState(), "worker-B");
        assertTrue(workerB.handleRun(runId));
        assertEquals("succeeded", string("SELECT status FROM runs WHERE run_id = ?", runId));
        assertEquals("done", string("SELECT outcome FROM runs WHERE run_id = ?", runId));
        assertEquals(1, count("SELECT attempt FROM runs WHERE run_id = ?", runId));
        assertEquals(2, count("SELECT lease_epoch FROM runs WHERE run_id = ?", runId));
        assertEquals(1, firstCalls.get(), "新 worker 从 cursor.next=second 续跑，first 不重跑");
        assertEquals(1, secondCalls.get(), "外部工具只成功执行一次（B）");
        assertTrue(count("SELECT COUNT(*) FROM run_events WHERE run_id = ? AND event_type = 'delta'"
                + " AND event_json LIKE '%resumed%'", runId) == 1);
    }

    @Test
    void t21ThreadDeletionTombstoneCancelsRunningAndPausedRunsAndRejectsLateCommits()
            throws Exception {
        RunRecord running = seedAndCreate("u1", "chat:t1");
        RunClaim claim = service.claim(running.runId(), "worker-1");
        RunCommitter committer = new RunCommitter(store, checkpointer, claim.lease(), 60);
        GraphState state = new GraphState(List.of(UserMessage.from("hi")), Map.of());
        committer.commit0(state, new RunCursor(1, running.runId(), 1, 1, "chat", true), 1);
        assertEquals(1, count("SELECT COUNT(*) FROM ab_thread_states WHERE thread_id = ?", "chat:t1"));
        long eventsBefore = count("SELECT COUNT(*) FROM run_events WHERE run_id = ?", running.runId());

        RunRecord pausedRun = seedAndCreate("u1", "chat:t2");
        RunClaim pausedClaim = service.claim(pausedRun.runId(), "worker-1");
        service.finish(pausedClaim.lease(), Events.RunTermination.PAUSED, null);
        RunCommitter pausedCommitter = new RunCommitter(store, checkpointer, pausedClaim.lease(), 60);
        // paused 已清租约，用 SQL 预置快照验证删除后无残留
        exec("REPLACE INTO ab_thread_states (thread_id, state_json, updated_at)"
                + " VALUES (?, ?, NOW(6))", "chat:t2", "{\"messages\":[],\"extra\":{}}");

        MysqlCoreStore coreStore = new MysqlCoreStore(settings.checkpointer);
        ThreadDeletionService deletion = new ThreadDeletionService(store, checkpointer, coreStore);
        deletion.deleteThread("chat:t1");
        deletion.deleteThread("chat:t2");

        assertEquals("cancelled", string("SELECT status FROM runs WHERE run_id = ?", running.runId()));
        assertEquals("cancelled", string("SELECT outcome FROM runs WHERE run_id = ?", running.runId()));
        assertNotNull(string("SELECT ended_at FROM runs WHERE run_id = ?", running.runId()));
        assertEquals("cancelled", string("SELECT status FROM runs WHERE run_id = ?", pausedRun.runId()));
        assertEquals(1, count("SELECT COUNT(*) FROM thread_deletions WHERE thread_id = ?", "chat:t1"));
        assertEquals(0, count("SELECT COUNT(*) FROM ab_thread_states WHERE thread_id IN ('chat:t1','chat:t2')"));
        assertEquals(0, count("SELECT COUNT(*) FROM thread_index WHERE thread_id IN ('chat:t1','chat:t2')"));

        assertThrows(RunLeaseLostException.class, () -> committer.commitNode(new GraphState(),
                new RunCursor(1, running.runId(), 1, 1, "chat", true),
                List.of(new RunEventDraft("delta", "{\"type\":\"delta\"}"))));
        assertEquals(0, count("SELECT COUNT(*) FROM ab_thread_states WHERE thread_id = ?", "chat:t1"),
                "墓碑后迟到提交不重建快照");
        assertEquals(eventsBefore, count("SELECT COUNT(*) FROM run_events WHERE run_id = ?",
                running.runId()), "迟到提交不追加事件");
        assertThrows(RunLeaseLostException.class, () -> pausedCommitter.commit0(new GraphState(),
                new RunCursor(1, pausedRun.runId(), 1, 1, "chat", true), 1));

        AtomicInteger tree = new AtomicInteger();
        AtomicInteger capture = new AtomicInteger();
        RunFinalizer finalizer = new RunFinalizer(store, r -> tree.incrementAndGet(),
                r -> capture.incrementAndGet(), null);
        assertTrue(finalizer.finalizeRun(running.runId()));
        assertEquals(0, tree.get(), "墓碑存在时 Finalizer 跳过树回写");
        assertEquals(0, capture.get());
        assertNotNull(string("SELECT finalized_at FROM runs WHERE run_id = ?", running.runId()));

        // 重启（新 store/checkpointer/finalizer 实例）：墓碑持久、状态仍无新行、旧租约迟到提交仍被拒。
        MysqlRunStore restartedStore = new MysqlRunStore(settings.checkpointer);
        MysqlCheckpointer restartedCp = new MysqlCheckpointer(settings.checkpointer);
        restartedCp.init();
        assertTrue(restartedStore.isThreadDeleted("chat:t1"), "重启后墓碑仍在");
        assertEquals(0, count("SELECT COUNT(*) FROM ab_thread_states WHERE thread_id = ?", "chat:t1"));
        RunCommitter restartedCommitter = new RunCommitter(restartedStore, restartedCp,
                claim.lease(), 60);
        assertThrows(RunLeaseLostException.class, () -> restartedCommitter.commit0(new GraphState(),
                new RunCursor(1, running.runId(), 1, 1, "chat", true), 1));
        assertEquals(0, count("SELECT COUNT(*) FROM ab_thread_states WHERE thread_id = ?", "chat:t1"),
                "重启后迟到提交仍不重建快照");
        RunFinalizer restartedFinalizer = new RunFinalizer(restartedStore,
                r -> tree.incrementAndGet(), r -> capture.incrementAndGet(), null);
        assertFalse(restartedFinalizer.finalizeRun(running.runId()),
                "已 finalized 的 run 不重复回写");
        assertTrue(restartedFinalizer.finalizeRun(pausedRun.runId()),
                "重启后补跑未 finalized 的 paused run");
        assertEquals(0, tree.get(), "墓碑存在时重启后的 Finalizer 仍跳过树回写");
        assertEquals(0, capture.get(), "墓碑存在时重启后的 Finalizer 仍跳过捕获");
    }

    @Test
    void reaperInterruptedTtlRetentionAndFinalizerCatchUpOnMysql() throws Exception {
        settings.run.interruptedTtlSeconds = 3600;
        RunClaim auto = claimFor(seedAndCreate("u1", "chat:t1"), "w1");
        exec("UPDATE runs SET lease_expires_at = DATE_SUB(NOW(6), INTERVAL 5 SECOND)"
                + " WHERE run_id = ?", auto.run().runId());
        RunMaintenance maintenance = new RunMaintenance(store, service, null, settings, true);
        RunMaintenance.Result reaped = maintenance.runOnce();
        assertEquals(1, reaped.expiredLeases());
        assertEquals("queued", string("SELECT status FROM runs WHERE run_id = ?", auto.run().runId()));
        assertEquals(1, count("SELECT attempt FROM runs WHERE run_id = ?", auto.run().runId()));
        assertEquals(2, count("SELECT dispatch_seq FROM runs WHERE run_id = ?", auto.run().runId()));
        assertNotNull(string("SELECT queued_at FROM runs WHERE run_id = ?", auto.run().runId()));
        assertEquals(1, count("SELECT COUNT(*) FROM outbox_events WHERE event_id = ?",
                RunDispatch.eventId(auto.run().runId(), 2)));

        RunClaim manual = claimFor(seedAndCreate("u1", "chat:t2"), "w2");
        exec("UPDATE runs SET lease_expires_at = DATE_SUB(NOW(6), INTERVAL 5 SECOND)"
                + " WHERE run_id = ?", manual.run().runId());
        RunMaintenance manualMaintenance = new RunMaintenance(store, service, null, settings, false);
        manualMaintenance.runOnce();
        assertEquals("interrupted", string("SELECT status FROM runs WHERE run_id = ?",
                manual.run().runId()));
        assertEquals("lease_expired", string("SELECT error_code FROM runs WHERE run_id = ?",
                manual.run().runId()));
        assertEquals(1, count("SELECT COUNT(*) FROM outbox_events WHERE payload_json LIKE ?",
                "%" + manual.run().runId() + "%"));
        exec("UPDATE runs SET updated_at = DATE_SUB(NOW(6), INTERVAL 7200 SECOND)"
                + " WHERE run_id = ?", manual.run().runId());
        RunMaintenance.Result expired = manualMaintenance.runOnce();
        assertEquals(1, expired.interruptedExpired());
        assertEquals("failed", string("SELECT status FROM runs WHERE run_id = ?", manual.run().runId()));
        assertEquals("interrupted_expired", string("SELECT error_code FROM runs WHERE run_id = ?",
                manual.run().runId()));
        assertEquals("interrupted_expired", string("SELECT outcome FROM runs WHERE run_id = ?",
                manual.run().runId()));
        assertNotNull(string("SELECT ended_at FROM runs WHERE run_id = ?", manual.run().runId()));

        settings.retention.enabled = true;
        settings.retention.dryRun = false;
        AtomicInteger tree = new AtomicInteger();
        RunFinalizer finalizer = new RunFinalizer(store, r -> tree.incrementAndGet(), null, null);
        RunClaim old = claimFor(seedAndCreate("u1", "chat:old"), "w3");
        service.finish(old.lease(), Events.RunTermination.DONE, null);
        exec("UPDATE runs SET ended_at = DATE_SUB(NOW(6), INTERVAL 40 DAY) WHERE run_id = ?",
                old.run().runId());
        RunClaim recent = claimFor(seedAndCreate("u1", "chat:recent"), "w4");
        service.finish(recent.lease(), Events.RunTermination.DONE, null);
        exec("UPDATE runs SET ended_at = DATE_SUB(NOW(6), INTERVAL 120 SECOND) WHERE run_id = ?",
                recent.run().runId());
        RunMaintenance withFinalizer = new RunMaintenance(store, service, finalizer, settings, true);
        RunMaintenance.Result result = withFinalizer.runOnce();
        assertTrue(result.purgedRuns() >= 1);
        assertEquals(0, count("SELECT COUNT(*) FROM runs WHERE run_id = ?", old.run().runId()));
        assertEquals(0, count("SELECT COUNT(*) FROM run_events WHERE run_id = ?", old.run().runId()));
        assertNotNull(string("SELECT finalized_at FROM runs WHERE run_id = ?", recent.run().runId()));
        assertEquals(1, tree.get());
        assertTrue(count("SELECT COUNT(*) FROM run_events WHERE run_id = ?", recent.run().runId()) > 0);
    }

    private RunClaim claimFor(RunRecord run, String owner) {
        return service.claim(run.runId(), owner);
    }
}
