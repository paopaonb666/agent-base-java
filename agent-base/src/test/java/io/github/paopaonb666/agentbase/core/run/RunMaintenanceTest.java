package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W3 RunMaintenance：reaper 限流/自动接管、stale queued、interrupted TTL、保留期、Finalizer 补跑。 */
class RunMaintenanceTest {

    private Settings settings;
    private MemoryRunStore store;
    private RunService service;

    @BeforeEach
    void setUp() {
        RunHealth.reset();
        settings = Settings.load(Map.of("ENV", "development"), null);
        store = new MemoryRunStore();
        service = new RunService(store, settings);
    }

    @AfterEach
    void tearDown() {
        RunHealth.reset();
    }

    private RunClaim createAndClaim(String threadId) {
        RunRecord run = service.createRun(NewRunRequest.of("u1", "chat", "chat", threadId));
        return service.claim(run.runId(), "w1");
    }

    private static void replaceRun(MemoryRunStore store, RunRecord run) throws Exception {
        Field stateField = MemoryRunStore.class.getDeclaredField("state");
        stateField.setAccessible(true);
        Object state = stateField.get(store);
        Field runsField = state.getClass().getDeclaredField("runs");
        runsField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, RunRecord> runs = (Map<String, RunRecord>) runsField.get(state);
        runs.put(run.runId(), run);
    }

    @Test
    void reaperAutoTakeoverRequeuesExpiredLeaseWithNewDispatchSeq() {
        RunClaim claim = createAndClaim("chat:t1");
        String runId = claim.run().runId();
        store.inTransaction(tx -> {
            RunRecord run = tx.lockRun(runId);
            tx.updateRun(RunRecord.builder(run)
                    .leaseExpiresAt(Instant.now().minusSeconds(5)).build());
            return null;
        });
        RunMaintenance maintenance = new RunMaintenance(store, service, null, settings, true);
        RunMaintenance.Result result = maintenance.runOnce();
        assertEquals(1, result.expiredLeases());
        RunRecord reaped = store.findRun(runId).orElseThrow();
        assertEquals(RunStatus.QUEUED, reaped.status());
        assertEquals(1, reaped.attempt(), "reaper 不消耗 attempt");
        assertEquals(2, reaped.dispatchSeq());
        assertNotNull(reaped.queuedAt());
        assertNull(reaped.leaseOwner());
        assertNull(reaped.errorCode());
        assertTrue(store.listOutboxEvents().stream().anyMatch(e ->
                e.eventId().equals(RunDispatch.eventId(runId, 2)) && "pending".equals(e.status())));
        RunClaim next = service.claim(runId, "w2");
        assertNotNull(next);
        assertEquals(2, next.run().attempt());
        assertEquals(2, next.run().leaseEpoch());
    }

    @Test
    void reaperWithoutAutoTakeoverLeavesInterruptedAndExhaustedAttemptFails() {
        settings.run.maxAttempts = 2;
        RunClaim claim = createAndClaim("chat:t1");
        String runId = claim.run().runId();
        store.inTransaction(tx -> {
            RunRecord run = tx.lockRun(runId);
            tx.updateRun(RunRecord.builder(run)
                    .leaseExpiresAt(Instant.now().minusSeconds(5)).build());
            return null;
        });
        RunMaintenance manual = new RunMaintenance(store, service, null, settings, false);
        RunMaintenance.Result result = manual.runOnce();
        assertEquals(1, result.expiredLeases());
        RunRecord interrupted = store.findRun(runId).orElseThrow();
        assertEquals(RunStatus.INTERRUPTED, interrupted.status());
        assertEquals("lease_expired", interrupted.errorCode());
        assertNull(interrupted.leaseOwner());
        assertEquals(1, interrupted.attempt());
        assertEquals(1, store.listOutboxEvents().size(), "不自动重排，无新 outbox");

        settings.run.maxAttempts = 1;
        RunClaim second = createAndClaim("chat:t2");
        String runId2 = second.run().runId();
        store.inTransaction(tx -> {
            RunRecord run = tx.lockRun(runId2);
            tx.updateRun(RunRecord.builder(run)
                    .leaseExpiresAt(Instant.now().minusSeconds(5)).build());
            return null;
        });
        RunMaintenance auto = new RunMaintenance(store, service, null, settings, true);
        auto.runOnce();
        RunRecord exhausted = store.findRun(runId2).orElseThrow();
        assertEquals(RunStatus.FAILED, exhausted.status());
        assertEquals("max_attempts", exhausted.errorCode());
        assertEquals("max_attempts", exhausted.outcome());
        assertNotNull(exhausted.endedAt());
    }

    @Test
    void staleQueuedResendAndInterruptedTtlExpiry() throws Exception {
        RunRecord queued = service.createRun(NewRunRequest.of("u1", "chat", "chat", "chat:t1"));
        store.inTransaction(tx -> {
            RunRecord run = tx.lockRun(queued.runId());
            tx.updateRun(RunRecord.builder(run)
                    .queuedAt(Instant.now().minusSeconds(120)).build());
            return null;
        });
        RunRecord fresh = service.createRun(NewRunRequest.of("u1", "chat", "chat", "chat:t2"));
        RunMaintenance maintenance = new RunMaintenance(store, service, null, settings, true);
        RunMaintenance.Result result = maintenance.runOnce();
        assertEquals(1, result.staleQueuedRequeued());
        RunRecord resent = store.findRun(queued.runId()).orElseThrow();
        assertEquals(2, resent.dispatchSeq());
        assertEquals(1, store.findRun(fresh.runId()).orElseThrow().dispatchSeq());
        List<RunOutboxEvent> events = store.listOutboxEvents();
        assertEquals(3, events.size(), "t1 两条 + t2 一条");
        assertEquals(3, events.stream().map(RunOutboxEvent::eventId).distinct().count());

        settings.run.interruptedTtlSeconds = 3600;
        RunClaim claim = createAndClaim("chat:t3");
        String runId = claim.run().runId();
        store.inTransaction(tx -> {
            RunRecord run = tx.lockRun(runId);
            tx.updateRun(RunRecord.builder(run)
                    .status(RunStatus.INTERRUPTED)
                    .leaseOwner(null)
                    .leaseExpiresAt(null)
                    .errorCode("lease_expired")
                    .build());
            return null;
        });
        RunRecord interrupted = store.findRun(runId).orElseThrow();
        replaceRun(store, RunRecord.builder(interrupted)
                .updatedAt(Instant.now().minusSeconds(7200)).build());
        RunMaintenance.Result expired = maintenance.runOnce();
        assertEquals(1, expired.interruptedExpired());
        RunRecord failed = store.findRun(runId).orElseThrow();
        assertEquals(RunStatus.FAILED, failed.status());
        assertEquals("interrupted_expired", failed.errorCode());
        assertEquals("interrupted_expired", failed.outcome());
        assertNotNull(failed.endedAt());
    }

    private static void backdateWorker(MemoryRunStore store, String instanceId, Instant at) throws Exception {
        Field workersField = MemoryRunStore.class.getDeclaredField("workers");
        workersField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> workers =
                (Map<String, Map<String, Object>>) workersField.get(store);
        workers.get(instanceId).put("last_heartbeat_at", at.toString());
    }

    @Test
    void staleWorkersAreMarkedStoppedAndCounted() throws Exception {
        store.heartbeatWorker("w-live", "worker");
        store.heartbeatWorker("w-stale", "worker");
        backdateWorker(store, "w-stale", Instant.now().minusSeconds(120));

        RunMaintenance maintenance = new RunMaintenance(store, service, null, settings, true);
        RunMaintenance.Result result = maintenance.runOnce();
        assertEquals(1, result.staleWorkersStopped());
        Map<String, String> statuses = new java.util.HashMap<>();
        for (Map<String, Object> w : store.listWorkers()) {
            statuses.put(String.valueOf(w.get("instance_id")), String.valueOf(w.get("status")));
        }
        assertEquals("running", statuses.get("w-live"));
        assertEquals("stopped", statuses.get("w-stale"));
        assertEquals(0, maintenance.runOnce().staleWorkersStopped(), "已 stopped 不重复计数");
    }

    @Test
    void retentionPurgesExpiredRunsAndFinalizerCatchesUp() {
        settings.retention.enabled = true;
        settings.retention.dryRun = false;
        AtomicInteger tree = new AtomicInteger();
        RunFinalizer finalizer = new RunFinalizer(store, r -> tree.incrementAndGet(), null, null);

        RunClaim old = createAndClaim("chat:old");
        service.finish(old.lease(), Events.RunTermination.DONE, null);
        store.inTransaction(tx -> {
            RunRecord run = tx.lockRun(old.run().runId());
            tx.updateRun(RunRecord.builder(run)
                    .endedAt(Instant.now().minusSeconds(40L * 86400)).build());
            return null;
        });
        RunClaim recent = createAndClaim("chat:recent");
        service.finish(recent.lease(), Events.RunTermination.DONE, null);
        store.inTransaction(tx -> {
            RunRecord run = tx.lockRun(recent.run().runId());
            tx.updateRun(RunRecord.builder(run)
                    .endedAt(Instant.now().minusSeconds(120)).build());
            return null;
        });

        RunMaintenance maintenance = new RunMaintenance(store, service, finalizer, settings, true);
        RunMaintenance.Result result = maintenance.runOnce();
        assertEquals(1, result.purgedRuns());
        assertEquals(1, result.finalized());
        assertTrue(store.findRun(old.run().runId()).isEmpty(), "超期终态 run 被清理");
        assertTrue(store.listEvents(old.run().runId(), 0, 100).isEmpty(), "run_events 同批删除");
        RunRecord kept = store.findRun(recent.run().runId()).orElseThrow();
        assertNotNull(kept.finalizedAt());
        assertEquals(1, tree.get());
        assertFalse(store.listEvents(recent.run().runId(), 0, 100).isEmpty());
    }
}
