package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.MysqlCheckpointer;
import io.github.paopaonb666.agentbase.core.llm.CircuitBreakedModelRuntime;
import io.github.paopaonb666.agentbase.core.storage.MysqlCoreStore;
import io.github.paopaonb666.agentbase.core.storage.ThreadIndexRecord;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真 MySQL 8 集成测试（W1 DoD）：CAS 并发、序号分配、配额并发 5 创 3 成功、
 * resumed 写 ended_at/outcome、uk_runs_resume_of、I1 线程独占、RunDispatch
 * outbox 调度列、ThreadDeletionService 单事务墓碑/取消/删状态索引。
 */
class MysqlRunStoreIntegrationTest {

    private Settings settings;
    private MysqlRunStore store;
    private RunService service;

    @BeforeEach
    void setUp() throws Exception {
        MysqlTestSupport.assumeAvailable();
        MysqlTestSupport.dropAll();
        MysqlTestSupport.ensureSchema();
        settings = MysqlTestSupport.settings();
        store = new MysqlRunStore(settings.checkpointer);
        service = new RunService(store, settings);
    }

    private RunRecord create(String userId, String threadId) {
        return service.createRun(NewRunRequest.of(userId, "chat", "chat", threadId));
    }

    private RunRecord seedAndCreate(String userId, String threadId) throws SQLException {
        MysqlTestSupport.seedThreadIndex(threadId, userId, "chat");
        return create(userId, threadId);
    }

    private RunClaim seedAndClaim(String userId, String threadId, String owner) throws SQLException {
        RunRecord run = seedAndCreate(userId, threadId);
        RunClaim claim = service.claim(run.runId(), owner);
        assertNotNull(claim);
        return claim;
    }

    private static RunLease lease(RunClaim claim) {
        return claim.lease();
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

    private static Instant timestamp(String sql, Object... params) throws SQLException {
        try (Connection conn = MysqlTestSupport.connect();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                Timestamp ts = rs.getTimestamp(1);
                return ts == null ? null : ts.toInstant();
            }
        }
    }

    private RunOutboxEvent outboxEvent(String eventId) {
        return store.listOutboxEvents().stream()
                .filter(e -> e.eventId().equals(eventId))
                .findFirst().orElse(null);
    }

    @Test
    void createRunPersistsQueuedAndRunDispatchWritesScheduledOutbox() throws Exception {
        RunRecord run = seedAndCreate("u1", "chat:t1");
        assertEquals(RunStatus.QUEUED, run.status());
        assertEquals(0, run.attempt());
        assertEquals(1, run.dispatchSeq());
        assertEquals("queued", string("SELECT status FROM runs WHERE run_id = ?", run.runId()));
        assertEquals(1, count("SELECT dispatch_seq FROM runs WHERE run_id = ?", run.runId()));
        assertNotNull(timestamp("SELECT queued_at FROM runs WHERE run_id = ?", run.runId()));
        assertEquals("pending", string("SELECT status FROM outbox_events WHERE event_id = ?",
                RunDispatch.eventId(run.runId(), 1)));
        assertEquals("{\"run_id\":\"" + run.runId() + "\"}",
                string("SELECT payload_json FROM outbox_events WHERE event_id = ?",
                        RunDispatch.eventId(run.runId(), 1)));
        assertEquals("run.execute", string("SELECT event_type FROM outbox_events WHERE event_id = ?",
                RunDispatch.eventId(run.runId(), 1)));

        String delayedId = store.inTransaction(tx -> tx.enqueueDispatch(run.runId(), 3L));
        assertEquals(RunDispatch.eventId(run.runId(), 2), delayedId);
        RunOutboxEvent delayed = outboxEvent(delayedId);
        assertNotNull(delayed);
        long delaySeconds = Duration.between(delayed.createdAt(), delayed.availableAt()).getSeconds();
        assertTrue(delaySeconds >= 2 && delaySeconds <= 4, "delaySeconds=" + delaySeconds);
        assertEquals(2, count("SELECT dispatch_seq FROM runs WHERE run_id = ?", run.runId()));

        String directId;
        try (Connection conn = MysqlTestSupport.connect()) {
            conn.setAutoCommit(false);
            directId = RunDispatch.enqueue(conn, run.runId(), 0L);
            conn.commit();
        }
        assertEquals(RunDispatch.eventId(run.runId(), 3), directId);
        assertEquals(3, count("SELECT dispatch_seq FROM runs WHERE run_id = ?", run.runId()));

        try (Connection conn = MysqlTestSupport.connect()) {
            conn.setAutoCommit(false);
            RunDispatch.enqueue(conn, run.runId(), 5L);
            conn.rollback();
        }
        assertEquals(3, count("SELECT dispatch_seq FROM runs WHERE run_id = ?", run.runId()));
        assertEquals(3L, count("SELECT COUNT(*) FROM outbox_events WHERE event_type = 'run.execute'"));
        assertThrows(RunNotFoundException.class, () -> store.inTransaction(tx -> tx.enqueueDispatch("missing", 0)));
        assertThrows(RunNotFoundException.class, () -> {
            try (Connection conn = MysqlTestSupport.connect()) {
                RunDispatch.enqueue(conn, "missing", 0L);
            }
        });
    }

    @Test
    void concurrentCreateSameThreadExactlyOneWins() throws Exception {
        MysqlTestSupport.seedThreadIndex("chat:t1", "u1", "chat");
        int threads = 5;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        AtomicInteger success = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        List<String> other = new java.util.concurrent.CopyOnWriteArrayList<>();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await(10, TimeUnit.SECONDS);
                        create("u1", "chat:t1");
                        success.incrementAndGet();
                    } catch (RunConflictException e) {
                        if ("thread_busy".equals(e.reason())) {
                            conflicts.incrementAndGet();
                        } else {
                            other.add("conflict:" + e.reason());
                        }
                    } catch (Throwable e) {
                        other.add(e.getClass().getSimpleName() + ":" + e.getMessage());
                    }
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(List.of(), other);
        assertEquals(1, success.get());
        assertEquals(threads - 1, conflicts.get());
        assertEquals(1L, count("SELECT COUNT(*) FROM runs WHERE thread_id = 'chat:t1'"
                + " AND status IN ('queued','running','paused','interrupted')"));
        assertEquals(1L, count("SELECT COUNT(*) FROM outbox_events WHERE event_type = 'run.execute'"));
    }

    @Test
    void quotaConcurrencyFiveCreatesThreeSucceed() throws Exception {
        settings.run.maxActivePerUser = 3;
        for (int i = 1; i <= 5; i++) {
            MysqlTestSupport.seedThreadIndex("chat:t" + i, "u1", "chat");
        }
        int threads = 5;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        AtomicInteger success = new AtomicInteger();
        AtomicInteger quota = new AtomicInteger();
        List<String> other = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<String> successIds = new java.util.concurrent.CopyOnWriteArrayList<>();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 1; i <= threads; i++) {
                String threadId = "chat:t" + i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await(10, TimeUnit.SECONDS);
                        RunRecord run = create("u1", threadId);
                        successIds.add(run.runId());
                        success.incrementAndGet();
                    } catch (RunQuotaExceededException e) {
                        if ("rate_limited".equals(e.reason())) {
                            quota.incrementAndGet();
                        } else {
                            other.add("quota:" + e.reason());
                        }
                    } catch (Throwable e) {
                        other.add(e.getClass().getSimpleName() + ":" + e.getMessage());
                    }
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(List.of(), other);
        assertEquals(3, success.get());
        assertEquals(2, quota.get());
        assertEquals(3, successIds.stream().distinct().count());
        assertEquals(3L, count("SELECT COUNT(*) FROM runs WHERE user_id = 'u1'"
                + " AND status IN ('queued','running','paused','interrupted')"));
        assertEquals(3L, count("SELECT COUNT(*) FROM outbox_events WHERE event_type = 'run.execute'"));
    }

    @Test
    void claimConcurrencyExactlyOneLeaseWins() throws Exception {
        RunRecord run = seedAndCreate("u1", "chat:t1");
        int threads = 5;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<RunClaim> claims = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<String> other = new java.util.concurrent.CopyOnWriteArrayList<>();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                String owner = "worker-" + i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await(10, TimeUnit.SECONDS);
                        RunClaim claim = service.claim(run.runId(), owner);
                        if (claim != null) {
                            claims.add(claim);
                        }
                    } catch (Throwable e) {
                        other.add(e.getClass().getSimpleName() + ":" + e.getMessage());
                    }
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(List.of(), other);
        assertEquals(1, claims.size());
        RunClaim winner = claims.get(0);
        assertEquals(RunStatus.RUNNING, winner.run().status());
        assertEquals(1, winner.run().attempt());
        assertEquals(1, winner.run().leaseEpoch());
        assertEquals(1, count("SELECT attempt FROM runs WHERE run_id = ?", run.runId()));
        assertEquals(1, count("SELECT lease_epoch FROM runs WHERE run_id = ?", run.runId()));
        assertEquals(winner.lease().owner(), string("SELECT lease_owner FROM runs WHERE run_id = ?", run.runId()));
        assertEquals(1L, count("SELECT COUNT(*) FROM runs WHERE run_id = ? AND lease_expires_at > NOW(6)",
                run.runId()));
        assertNotNull(timestamp("SELECT started_at FROM runs WHERE run_id = ?", run.runId()));
        assertNotNull(timestamp("SELECT heartbeat_at FROM runs WHERE run_id = ?", run.runId()));
        assertNull(service.claim("missing", "w"));
        assertNull(service.claim(run.runId(), "another"));
    }

    @Test
    void concurrentEventAppendAllocatesContiguousSeqAndFences() throws Exception {
        RunClaim claim = seedAndClaim("u1", "chat:t1", "worker-1");
        String runId = claim.run().runId();
        RunLease lease = lease(claim);
        int threads = 4;
        int perThread = 5;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Long> seqs = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<String> other = new java.util.concurrent.CopyOnWriteArrayList<>();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                int worker = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await(10, TimeUnit.SECONDS);
                        for (int j = 0; j < perThread; j++) {
                            String json = "{\"type\":\"delta\",\"content\":\"w" + worker + "-" + j + "\"}";
                            List<Long> allocated = store.inTransaction(tx -> tx.appendEvents(
                                    runId, lease.owner(), lease.epoch(), lease.attempt(),
                                    List.of(new RunEventDraft("delta", json))));
                            seqs.addAll(allocated);
                        }
                    } catch (Throwable e) {
                        other.add(e.getClass().getSimpleName() + ":" + e.getMessage());
                    }
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(List.of(), other);
        assertEquals(threads * perThread, seqs.size());
        List<Long> sorted = new ArrayList<>(seqs);
        sorted.sort(Long::compare);
        for (int i = 0; i < sorted.size(); i++) {
            assertEquals(i + 1L, sorted.get(i));
        }
        assertEquals(20L, count("SELECT COUNT(*) FROM run_events WHERE run_id = ?", runId));
        assertEquals(20L, count("SELECT last_seq FROM runs WHERE run_id = ?", runId));
        assertEquals(1L, count("SELECT COUNT(DISTINCT attempt) FROM run_events WHERE run_id = ?", runId));
        assertEquals(20L, count("SELECT COUNT(*) FROM run_events WHERE run_id = ? AND attempt = 1", runId));

        List<Long> batch = store.inTransaction(tx -> tx.appendEvents(runId, lease.owner(),
                lease.epoch(), lease.attempt(), List.of(
                        new RunEventDraft("step", "{\"type\":\"step\"}"),
                        new RunEventDraft("done", "{\"type\":\"done\"}"))));
        assertEquals(List.of(21L, 22L), batch);
        List<RunEventRecord> events = store.listEvents(runId, 20, 10);
        assertEquals(2, events.size());
        assertEquals(21L, events.get(0).seq());
        assertEquals("step", events.get(0).eventType());
        assertEquals(22L, events.get(1).seq());
        assertEquals("done", events.get(1).eventType());
        assertEquals(1, store.listEvents(runId, 0, 1).size());
        assertTrue(store.listEvents(runId, 22, 10).isEmpty());

        assertThrows(RunLeaseLostException.class, () -> store.inTransaction(tx -> tx.appendEvents(
                runId, "bad", lease.epoch(), lease.attempt(),
                List.of(new RunEventDraft("step", "{}")))));
        assertThrows(RunLeaseLostException.class, () -> store.inTransaction(tx -> tx.appendEvents(
                runId, lease.owner(), lease.epoch() + 1, lease.attempt(),
                List.of(new RunEventDraft("step", "{}")))));
        assertEquals(List.of(), store.inTransaction(tx -> tx.appendEvents(runId, "bad", 99,
                lease.attempt(), List.of())));
        assertEquals(22L, count("SELECT last_seq FROM runs WHERE run_id = ?", runId));

        service.finish(lease, Events.RunTermination.DONE, null);
        assertThrows(RunLeaseLostException.class, () -> store.inTransaction(tx -> tx.appendEvents(
                runId, lease.owner(), lease.epoch(), lease.attempt(),
                List.of(new RunEventDraft("step", "{}")))));
    }

    @Test
    void finishMappingsPersistRetriesAndTruncateErrorMessage() throws Exception {
        settings.run.maxAttempts = 2;

        RunClaim done = seedAndClaim("u1", "chat:done", "worker-1");
        RunRecord doneRun = service.finish(done.lease(), Events.RunTermination.DONE, null);
        assertEquals(RunStatus.SUCCEEDED, doneRun.status());
        assertEquals("done", doneRun.outcome());
        assertNotNull(doneRun.endedAt());
        assertNull(doneRun.leaseOwner());
        assertEquals("succeeded", string("SELECT status FROM runs WHERE run_id = ?", done.run().runId()));
        assertEquals(1L, count("SELECT COUNT(*) FROM runs WHERE run_id = ? AND ended_at IS NOT NULL"
                + " AND lease_owner IS NULL AND lease_expires_at IS NULL", done.run().runId()));

        RunClaim partial = seedAndClaim("u1", "chat:partial", "worker-1");
        RunRecord partialRun = service.finish(partial.lease(), Events.RunTermination.PARTIAL, null);
        assertEquals(RunStatus.SUCCEEDED, partialRun.status());
        assertEquals("partial", partialRun.outcome());

        RunClaim recursion = seedAndClaim("u1", "chat:recursion", "worker-1");
        RunRecord recursionRun = service.finish(recursion.lease(), Events.RunTermination.RECURSION_LIMIT, "limit");
        assertEquals(RunStatus.FAILED, recursionRun.status());
        assertEquals("recursion_limit", recursionRun.outcome());
        assertEquals("recursion_limit", recursionRun.errorCode());

        RunClaim failed = seedAndClaim("u1", "chat:failed", "worker-1");
        RunRecord requeued = service.finish(failed.lease(), Events.RunTermination.FAILED, "first");
        assertEquals(RunStatus.QUEUED, requeued.status());
        assertEquals("failed", requeued.outcome());
        assertEquals("run_failed", requeued.errorCode());
        assertNull(requeued.endedAt());
        assertEquals(2, requeued.dispatchSeq());
        assertNotNull(outboxEvent(RunDispatch.eventId(failed.run().runId(), 2)));
        RunClaim failedSecond = service.claim(failed.run().runId(), "worker-2");
        assertNotNull(failedSecond);
        assertEquals(2, failedSecond.run().attempt());
        RunRecord failedFinal = service.finish(failedSecond.lease(), Events.RunTermination.FAILED,
                "x".repeat(600));
        assertEquals(RunStatus.FAILED, failedFinal.status());
        assertNotNull(failedFinal.endedAt());
        assertEquals(512L, count("SELECT CHAR_LENGTH(error_message) FROM runs WHERE run_id = ?",
                failed.run().runId()));

        RunClaim llm = seedAndClaim("u1", "chat:llm", "worker-1");
        RunRecord llmQueued = service.finish(llm.lease(), Events.RunTermination.INTERNAL_ERROR,
                new CircuitBreakedModelRuntime.CircuitOpenException("open", 1), "circuit");
        assertEquals(RunStatus.QUEUED, llmQueued.status());
        assertEquals("llm_unavailable", llmQueued.outcome());
        assertEquals("llm_unavailable", llmQueued.errorCode());
        RunClaim llmSecond = service.claim(llm.run().runId(), "worker-2");
        assertEquals(2, llmSecond.run().attempt());
        RunRecord llmFailed = service.finish(llmSecond.lease(), Events.RunTermination.INTERNAL_ERROR,
                new SQLException("db"), "internal");
        assertEquals(RunStatus.FAILED, llmFailed.status());
        assertEquals("internal_error", llmFailed.outcome());
        assertEquals("internal_error", llmFailed.errorCode());

        RunClaim paused = seedAndClaim("u1", "chat:paused", "worker-1");
        RunRecord pausedRun = service.finish(paused.lease(), Events.RunTermination.PAUSED, null);
        assertEquals(RunStatus.PAUSED, pausedRun.status());
        assertEquals("paused", pausedRun.outcome());
        assertNull(pausedRun.endedAt());

        RunClaim wrong = seedAndClaim("u1", "chat:wrong", "worker-1");
        assertThrows(RunLeaseLostException.class, () -> service.finish(
                new RunLease(wrong.run().runId(), "other", wrong.lease().epoch(), 1, null),
                Events.RunTermination.DONE, null));
        assertEquals("running", string("SELECT status FROM runs WHERE run_id = ?", wrong.run().runId()));
        assertThrows(RunLeaseLostException.class, () -> service.finish(
                new RunLease(wrong.run().runId(), "worker-1", wrong.lease().epoch() + 1, 1, null),
                Events.RunTermination.DONE, null));
        assertThrows(RunLeaseLostException.class, () -> service.finish(
                new RunLease("missing", "worker-1", 1, 1, null),
                Events.RunTermination.DONE, null));
    }

    @Test
    void threadBusyDecrementsAttemptBacksOffAndExhausts() throws Exception {
        settings.run.busyMaxRetries = 2;
        settings.run.busyRetrySeconds = 3;
        RunClaim claim = seedAndClaim("u1", "chat:busy", "worker-1");
        String runId = claim.run().runId();
        RunRecord busy = service.finish(claim.lease(), Events.RunTermination.THREAD_BUSY, "busy");
        assertEquals(RunStatus.QUEUED, busy.status());
        assertEquals(0, busy.attempt());
        assertEquals(1, busy.busyRetries());
        assertEquals(2, busy.dispatchSeq());
        assertNull(busy.outcome());
        assertNull(busy.errorCode());
        assertNull(busy.leaseOwner());
        RunOutboxEvent event = outboxEvent(RunDispatch.eventId(runId, 2));
        assertNotNull(event);
        long delay = Duration.between(event.createdAt(), event.availableAt()).getSeconds();
        assertTrue(delay >= 2 && delay <= 4, "delay=" + delay);
        // 退避到期后 outbox relay 真的把重投消息发出去（attempt 净不变、busy_retries=1）。
        exec("UPDATE outbox_events SET available_at = DATE_SUB(NOW(6), INTERVAL 1 SECOND)"
                + " WHERE event_id = ?", RunDispatch.eventId(runId, 2));
        List<String> delivered = new ArrayList<>();
        RunOutboxRelay relay = new RunOutboxRelay(store, e -> delivered.add(e.eventId()),
                "relay-busy", 10);
        assertTrue(relay.relayOnce() >= 1);
        assertTrue(delivered.contains(RunDispatch.eventId(runId, 2)), "重投消息送达 broker");
        assertEquals(0, count("SELECT attempt FROM runs WHERE run_id = ?", runId),
                "THREAD_BUSY 不消耗 attempt");
        assertEquals(1, count("SELECT busy_retries FROM runs WHERE run_id = ?", runId));
        RunClaim again = service.claim(runId, "worker-2");
        assertEquals(1, again.run().attempt());
        RunRecord exhausted = service.finish(again.lease(), Events.RunTermination.THREAD_BUSY, "still busy");
        assertEquals(RunStatus.FAILED, exhausted.status());
        assertEquals("thread_busy", exhausted.errorCode());
        assertEquals(2, exhausted.busyRetries());
        assertEquals(0, exhausted.attempt());
        assertNotNull(exhausted.endedAt());
        assertEquals(2L, count("SELECT COUNT(*) FROM outbox_events WHERE event_type = 'run.execute'"
                + " AND payload_json LIKE ?", "%" + runId + "%"));
    }

    @Test
    void cancelResumePausedAndInterruptedAndUkResumeOf() throws Exception {
        RunClaim pausedClaim = seedAndClaim("u1", "chat:paused", "worker-1");
        String pausedId = pausedClaim.run().runId();
        service.finish(pausedClaim.lease(), Events.RunTermination.PAUSED, null);
        ResumeResult resumed = service.resume(pausedId);
        assertTrue(resumed.createdNewRun());
        assertEquals(RunStatus.RESUMED, resumed.source().status());
        assertEquals("resumed", resumed.source().outcome());
        assertNotNull(resumed.source().endedAt());
        assertEquals(resumed.run().runId(), resumed.source().consumedByRunId());
        assertEquals(1L, count("SELECT COUNT(*) FROM runs WHERE run_id = ? AND status = 'resumed'"
                + " AND outcome = 'resumed' AND ended_at IS NOT NULL AND consumed_by_run_id = ?",
                pausedId, resumed.run().runId()));
        assertEquals(RunStatus.QUEUED, resumed.run().status());
        assertEquals(RunKind.RESUME, resumed.run().kind());
        assertEquals(pausedId, resumed.run().resumeOf());
        assertEquals(1, resumed.run().dispatchSeq());
        assertEquals(resumed.run(), store.findRunByResumeOf(pausedId).orElseThrow());
        assertThrows(RunConflictException.class, () -> service.resume(pausedId));

        String duplicateId = RunIds.newRunId();
        SQLException duplicate = assertThrows(SQLException.class, () -> {
            try (Connection conn = MysqlTestSupport.connect();
                 PreparedStatement ps = conn.prepareStatement(
                         "INSERT INTO runs (run_id, user_id, module, graph_module, thread_id,"
                                 + " kind, mode, profile, status, resume_of) VALUES (?, 'u1', 'chat',"
                                 + " 'chat', 'chat:paused', 'resume', 'chat', 'main', 'queued', ?)")) {
                ps.setString(1, duplicateId);
                ps.setString(2, pausedId);
                ps.executeUpdate();
            }
        });
        assertEquals(1062, duplicate.getErrorCode());

        RunClaim interruptedClaim = seedAndClaim("u1", "chat:interrupted", "worker-1");
        String interruptedId = interruptedClaim.run().runId();
        store.inTransaction(tx -> {
            RunRecord locked = tx.lockRun(interruptedId);
            tx.updateRun(RunRecord.builder(locked).status(RunStatus.INTERRUPTED)
                    .leaseOwner(null).leaseExpiresAt(null).build());
            return null;
        });
        ResumeResult requeued = service.resume(interruptedId);
        assertFalse(requeued.createdNewRun());
        assertEquals(RunStatus.QUEUED, requeued.run().status());
        assertEquals(1, requeued.run().attempt());
        assertEquals(2, requeued.run().dispatchSeq());
        assertNotNull(requeued.run().queuedAt());
        assertNull(requeued.run().outcome());
        RunClaim reclaimed = service.claim(interruptedId, "worker-3");
        assertEquals(2, reclaimed.run().attempt());
        assertEquals(2, reclaimed.run().leaseEpoch());

        RunRecord queued = seedAndCreate("u1", "chat:cancel-queued");
        RunRecord cancelled = service.cancel(queued.runId());
        assertEquals(RunStatus.CANCELLED, cancelled.status());
        assertEquals("cancelled", cancelled.outcome());
        assertNotNull(cancelled.endedAt());
        assertNotNull(cancelled.cancelRequestedAt());
        assertEquals(cancelled, service.cancel(queued.runId()));
        assertNull(service.claim(queued.runId(), "w"));
        assertThrows(RunNotFoundException.class, () -> service.cancel(queued.runId(), "u2"));
        assertThrows(RunNotFoundException.class, () -> service.cancel("missing"));
        assertThrows(RunConflictException.class, () -> service.cancel(resumed.source().runId()));

        RunClaim running = seedAndClaim("u1", "chat:cancel-running", "worker-1");
        RunRecord cancelRequested = service.cancel(running.run().runId());
        assertEquals(RunStatus.RUNNING, cancelRequested.status());
        assertNotNull(cancelRequested.cancelRequestedAt());
        assertEquals(cancelRequested.cancelRequestedAt(),
                service.cancel(running.run().runId()).cancelRequestedAt());
        service.finish(running.lease(), Events.RunTermination.CANCELLED, null);

        RunClaim pausedCancel = seedAndClaim("u1", "chat:cancel-paused", "worker-1");
        service.finish(pausedCancel.lease(), Events.RunTermination.PAUSED, null);
        assertEquals(RunStatus.CANCELLED, service.cancel(pausedCancel.run().runId()).status());

        RunClaim interruptedCancel = seedAndClaim("u1", "chat:cancel-interrupted", "worker-1");
        store.inTransaction(tx -> {
            RunRecord locked = tx.lockRun(interruptedCancel.run().runId());
            tx.updateRun(RunRecord.builder(locked).status(RunStatus.INTERRUPTED)
                    .leaseOwner(null).leaseExpiresAt(null).build());
            return null;
        });
        assertEquals(RunStatus.CANCELLED, service.cancel(interruptedCancel.run().runId()).status());
        assertThrows(RunConflictException.class, () -> service.resume(interruptedCancel.run().runId()));
    }

    @Test
    void steerPersistsQueueLimitAndConsumption() throws Exception {
        RunRecord queued = seedAndCreate("u1", "chat:queued");
        assertThrows(RunConflictException.class, () -> service.steer(queued.runId(), "u1", "hi"));
        RunClaim claim = service.claim(queued.runId(), "worker-1");
        assertNotNull(claim);
        String runId = queued.runId();
        assertThrows(RunNotFoundException.class, () -> service.steer(runId, "u2", "hi"));
        assertThrows(RunNotFoundException.class, () -> service.steer("missing", "u1", "hi"));
        assertThrows(IllegalArgumentException.class, () -> service.steer(runId, "u1", "bad", "hi"));
        assertThrows(IllegalArgumentException.class, () -> service.steer(runId, "u1", null));
        for (int i = 0; i < 16; i++) {
            RunSteer steer = service.steer(runId, "u1", i % 2 == 0 ? "user" : "system", "msg-" + i);
            assertEquals(i + 1, steer.id());
            assertFalse(steer.consumed());
        }
        RunQuotaExceededException full = assertThrows(RunQuotaExceededException.class,
                () -> service.steer(runId, "u1", "overflow"));
        assertEquals("rate_limited", full.reason());
        assertEquals(16, full.current());
        assertEquals(16, full.limit());
        assertEquals(16L, count("SELECT COUNT(*) FROM run_steers WHERE run_id = ? AND consumed_at IS NULL", runId));
        List<RunSteer> pending = store.listPendingSteers(runId, 100);
        assertEquals(16, pending.size());
        List<RunSteer> locked = store.inTransaction(tx -> tx.lockPendingSteers(runId, 5));
        assertEquals(5, locked.size());
        assertEquals(0, (int) store.inTransaction(tx -> tx.markSteersConsumed(List.of())));
        int consumed = store.inTransaction(tx -> tx.markSteersConsumed(
                locked.stream().map(RunSteer::id).toList()));
        assertEquals(5, consumed);
        assertEquals(11, store.listPendingSteers(runId, 100).size());
        assertEquals(0, (int) store.inTransaction(tx -> tx.markSteersConsumed(List.of(9999L))));
        assertNotNull(service.steer(runId, "u1", "after-consume"));
        assertEquals(12, store.listPendingSteers(runId, 100).size());
        service.finish(claim.lease(), Events.RunTermination.DONE, null);
        assertThrows(RunConflictException.class, () -> service.steer(runId, "u1", "late"));
    }

    @Test
    void threadDeletionServiceMysqlTombstoneCancelsAndDeletesStateInOneTransaction() throws Exception {
        MysqlCheckpointer checkpointer = new MysqlCheckpointer(settings.checkpointer);
        checkpointer.init();
        checkpointer.put("chat:t1", new GraphState());
        checkpointer.put("chat:t1@chat", new GraphState());
        MysqlCoreStore coreStore = new MysqlCoreStore(settings.checkpointer);
        coreStore.claimThreadIndex(ThreadIndexRecord.create("chat:t1", "u1", "chat", "标题"));
        RunRecord run = create("u1", "chat:t1");
        RunClaim claim = service.claim(run.runId(), "worker-1");
        assertNotNull(claim);

        ThreadDeletionService deletion = new ThreadDeletionService(store, checkpointer, coreStore);
        ThreadDeletionResult result = deletion.deleteThread("chat:t1", List.of("chat:t1@chat"));
        assertEquals("chat:t1", result.threadId());
        assertEquals(List.of(run.runId()), result.cancelledRunIds());
        assertEquals(1L, count("SELECT COUNT(*) FROM thread_deletions WHERE thread_id = 'chat:t1'"));
        assertEquals(1L, count("SELECT COUNT(*) FROM runs WHERE run_id = ? AND status = 'cancelled'"
                + " AND outcome = 'cancelled' AND ended_at IS NOT NULL AND cancel_requested_at IS NOT NULL"
                + " AND lease_owner IS NULL AND lease_expires_at IS NULL", run.runId()));
        assertTrue(store.isThreadDeleted("chat:t1"));
        assertNull(checkpointer.get("chat:t1"));
        assertNull(checkpointer.get("chat:t1@chat"));
        assertNull(coreStore.getThreadIndex("chat:t1"));
        assertEquals(0L, count("SELECT COUNT(*) FROM ab_thread_states WHERE thread_id IN ('chat:t1','chat:t1@chat')"));
        assertEquals(0L, count("SELECT COUNT(*) FROM thread_index WHERE thread_id = 'chat:t1'"));

        ThreadDeletionResult again = deletion.deleteThread("chat:t1");
        assertTrue(again.cancelledRunIds().isEmpty());
        assertEquals(1L, count("SELECT COUNT(*) FROM thread_deletions WHERE thread_id = 'chat:t1'"));
    }

    @Test
    void staleWorkersAreMarkedStopped() throws Exception {
        exec("DELETE FROM worker_instances");
        store.heartbeatWorker("w-live", "worker");
        store.heartbeatWorker("w-stale", "worker");
        exec("UPDATE worker_instances SET last_heartbeat_at = DATE_SUB(NOW(6), INTERVAL 10 MINUTE) "
                + "WHERE instance_id = ?", "w-stale");

        assertEquals(1, store.markStaleWorkersStopped(60));
        java.util.Map<String, String> statuses = new java.util.HashMap<>();
        for (java.util.Map<String, Object> w : store.listWorkers()) {
            statuses.put(String.valueOf(w.get("instance_id")), String.valueOf(w.get("status")));
        }
        assertEquals("running", statuses.get("w-live"));
        assertEquals("stopped", statuses.get("w-stale"));
        assertEquals(0, store.markStaleWorkersStopped(60));
    }

    @Test
    void listReadsAndMissingRunBranches() throws Exception {
        RunRecord r1 = seedAndCreate("u1", "chat:t1");
        RunRecord r2 = seedAndCreate("u1", "chat:t2");
        assertEquals(List.of(r1), store.listRunsByThread("chat:t1"));
        assertEquals(2, store.listRunsByThread("chat:t2").size() + store.listRunsByThread("chat:t1").size());
        assertEquals(List.of(r2), store.listOccupyingRunsByThread("chat:t2"));
        assertEquals(2, store.countOccupyingRunsByUser("u1"));
        assertTrue(store.findRun("missing").isEmpty());
        assertTrue(store.findRunByResumeOf(null).isEmpty());
        assertTrue(store.findRunByResumeOf("missing").isEmpty());
        assertTrue(store.listPendingSteers("missing", 10).isEmpty());
        assertTrue(store.listEvents("missing", 0, 10).isEmpty());
        assertFalse(store.listOutboxEvents().isEmpty());
        assertFalse(store.isThreadDeleted("chat:none"));
        assertNull(service.claim("missing", "w"));
        assertThrows(RunNotFoundException.class, () -> store.inTransaction(tx -> {
            tx.updateRun(RunRecord.builder().runId("missing").status(RunStatus.QUEUED).build());
            return null;
        }));
        assertThrows(RunNotFoundException.class, () -> store.inTransaction(tx -> {
            tx.lockRun("missing");
            tx.enqueueDispatch("missing", 0);
            return null;
        }));
        store.close();
        assertEquals(2, store.listOutboxEvents().size());
    }
}
