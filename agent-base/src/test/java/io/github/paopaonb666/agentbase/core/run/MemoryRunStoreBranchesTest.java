package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** MemoryRunStore 边界分支：心跳/租约、outbox 生命周期、保留期、engineStats、列表过滤与默认值。 */
class MemoryRunStoreBranchesTest {

    private MemoryRunStore store;
    private RunService service;

    @BeforeEach
    void setUp() {
        store = new MemoryRunStore();
        service = new RunService(store, Settings.load(Map.of("ENV", "development"), null));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, RunRecord> runs(MemoryRunStore s) {
        try {
            Field stateField = MemoryRunStore.class.getDeclaredField("state");
            stateField.setAccessible(true);
            Object state = stateField.get(s);
            Field runsField = state.getClass().getDeclaredField("runs");
            runsField.setAccessible(true);
            return (Map<String, RunRecord>) runsField.get(state);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, RunOutboxEvent> outbox(MemoryRunStore s) {
        try {
            Field stateField = MemoryRunStore.class.getDeclaredField("state");
            stateField.setAccessible(true);
            Object state = stateField.get(s);
            Field f = state.getClass().getDeclaredField("outbox");
            f.setAccessible(true);
            return (Map<String, RunOutboxEvent>) f.get(state);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, List<RunEventRecord>> events(MemoryRunStore s) {
        try {
            Field stateField = MemoryRunStore.class.getDeclaredField("state");
            stateField.setAccessible(true);
            Object state = stateField.get(s);
            Field f = state.getClass().getDeclaredField("events");
            f.setAccessible(true);
            return (Map<String, List<RunEventRecord>>) f.get(state);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, List<RunSteer>> steers(MemoryRunStore s) {
        try {
            Field stateField = MemoryRunStore.class.getDeclaredField("state");
            stateField.setAccessible(true);
            Object state = stateField.get(s);
            Field f = state.getClass().getDeclaredField("steers");
            f.setAccessible(true);
            return (Map<String, List<RunSteer>>) f.get(state);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private RunClaim createClaimed(String user, String thread) {
        RunRecord run = service.createRun(NewRunRequest.of(user, "chat", "chat", thread));
        return service.claim(run.runId(), "owner-1");
    }

    private void mutateRun(String runId, java.util.function.UnaryOperator<RunRecord> fn) {
        store.inTransaction(tx -> {
            RunRecord r = tx.lockRun(runId);
            tx.updateRun(fn.apply(r));
            return null;
        });
    }

    @Test
    void heartbeatAndLeaseHeldCoverAllMismatchBranches() {
        RunClaim claim = createClaimed("u1", "chat:hb");
        RunLease lease = claim.lease();
        assertTrue(store.heartbeat(lease, 30));
        assertTrue(store.heartbeat(lease, 0));
        assertTrue(store.isLeaseHeld(lease));
        assertFalse(store.heartbeat(new RunLease(lease.runId(), "other", lease.epoch(), 1, lease.expiresAt()), 30));
        assertFalse(store.heartbeat(new RunLease(lease.runId(), lease.owner(), lease.epoch() + 1, 1, lease.expiresAt()), 30));
        assertFalse(store.heartbeat(new RunLease("missing", "owner-1", 1, 1, Instant.now()), 30));
        assertFalse(store.isLeaseHeld(new RunLease(lease.runId(), "other", lease.epoch(), 1, lease.expiresAt())));
        assertFalse(store.isLeaseHeld(new RunLease(lease.runId(), lease.owner(), lease.epoch() + 1, 1, lease.expiresAt())));
        assertFalse(store.isLeaseHeld(new RunLease("missing", "owner-1", 1, 1, Instant.now())));
        mutateRun(lease.runId(), r -> RunRecord.builder(r).leaseExpiresAt(Instant.now().minusSeconds(5)).build());
        assertFalse(store.isLeaseHeld(lease));
        mutateRun(lease.runId(), r -> RunRecord.builder(r).leaseExpiresAt(null).build());
        assertFalse(store.isLeaseHeld(lease));
        service.finish(lease, Events.RunTermination.DONE, "done");
        assertFalse(store.heartbeat(lease, 30));
    }

    @Test
    void outboxLifecycleCoversPublishFailureRetryDeadAndStats() throws Exception {
        RunRecord run = service.createRun(NewRunRequest.of("u1", "chat", "chat", "chat:ob"));
        // createRun 自带的首个 dispatch 先结算，避免干扰后续断言
        for (RunOutboxEvent initial : store.claimOutboxBatch("init", 10)) {
            assertTrue(store.markOutboxPublished(initial.eventId(), "init"));
        }
        // 未来 availableAt 不被领取（先建未来事件避免同刻排序干扰）
        store.inTransaction(tx -> tx.enqueueDispatch(run.runId(), 60));
        String eventId = store.inTransaction(tx -> tx.enqueueDispatch(run.runId(), 0));
        List<RunOutboxEvent> claimed = store.claimOutboxBatch("inst-1", 0);
        assertEquals(1, claimed.size());
        assertEquals(eventId, claimed.get(0).eventId(), () -> "claimed=" + claimed.get(0));
        assertFalse(store.markOutboxPublished(eventId, "other"));
        assertFalse(store.markOutboxPublished("missing", "inst-1"));
        assertTrue(store.markOutboxPublished(eventId, "inst-1"));
        assertFalse(store.markOutboxPublished(eventId, "inst-1"));

        String eventId2 = store.inTransaction(tx -> tx.enqueueDispatch(run.runId(), 0));
        List<RunOutboxEvent> batch2 = store.claimOutboxBatch("inst-1", 10);
        assertEquals(1, batch2.size());
        assertEquals(0, store.markOutboxFailure(eventId2, "other"));
        assertEquals(0, store.markOutboxFailure("missing", "inst-1"));
        assertEquals(1, store.markOutboxFailure(eventId2, "inst-1"));
        // 人工置为 inflight + attempts=19，下一次失败进入 dead
        RunOutboxEvent current = outbox(store).get(eventId2);
        outbox(store).put(eventId2, new RunOutboxEvent(current.eventId(), current.eventType(),
                current.payloadJson(), "inflight", 19, current.createdAt(), current.availableAt(),
                current.publishedAt(), "inst-1", Instant.now()));
        assertEquals(1, store.markOutboxFailure(eventId2, "inst-1"));
        assertEquals("dead", outbox(store).get(eventId2).status());

        // inflight 残留自愈：claimedAt 过期 → pending；null/未过期保持
        String eventId3 = store.inTransaction(tx -> tx.enqueueDispatch(run.runId(), 0));
        store.claimOutboxBatch("inst-2", 10);
        RunOutboxEvent inflight = outbox(store).get(eventId3);
        outbox(store).put(eventId3, new RunOutboxEvent(inflight.eventId(), inflight.eventType(),
                inflight.payloadJson(), "inflight", 0, inflight.createdAt(), inflight.availableAt(),
                null, "inst-2", Instant.now().minusSeconds(300)));
        assertEquals(1, store.resetStaleOutboxInflight(120));
        RunOutboxEvent pendingNow = outbox(store).get(eventId3);
        outbox(store).put(eventId3, new RunOutboxEvent(pendingNow.eventId(), pendingNow.eventType(),
                pendingNow.payloadJson(), "inflight", 0, pendingNow.createdAt(), pendingNow.availableAt(),
                null, "inst-2", null));
        assertEquals(0, store.resetStaleOutboxInflight(120));

        RunStore.OutboxStats stats = store.outboxStats();
        assertTrue(stats.pending() >= 1);
        assertEquals(1, stats.dead());
        assertTrue(stats.oldestPendingSeconds() >= 0);
        assertTrue(store.listOutboxEvents().size() >= 3);
    }

    @Test
    void purgeExpiredRunsRemovesRunsEventsSteersAndOrphanRows() {
        RunClaim claim = createClaimed("u1", "chat:purge");
        store.inTransaction(tx -> tx.appendEvents(claim.run().runId(), claim.run().leaseOwner(),
                claim.run().leaseEpoch(), claim.run().attempt(),
                List.of(new RunEventDraft("run", "{}"))));
        RunRecord run = service.finish(claim.lease(), Events.RunTermination.DONE, "done");
        Instant old = Instant.now().minusSeconds(40 * 86400L);
        mutateRun(run.runId(), r -> RunRecord.builder(r).endedAt(old).build());
        events(store).computeIfAbsent("orphan", k -> new java.util.ArrayList<>()).addAll(List.of(
                new RunEventRecord("orphan", 1, 1, "run", "{}", old),
                new RunEventRecord("orphan", 2, 1, "run", "{}", Instant.now()),
                new RunEventRecord("orphan2", 1, 1, "run", "{}", null)));
        steers(store).computeIfAbsent("orphan", k -> new java.util.ArrayList<>()).addAll(List.of(
                new RunSteer(1, "orphan", "u1", "user", "old", old, old),
                new RunSteer(2, "orphan", "u1", "user", "new", Instant.now(), Instant.now()),
                new RunSteer(3, "orphan", "u1", "user", "pending", null, Instant.now())));
        steers(store).computeIfAbsent("orphan2", k -> new java.util.ArrayList<>()).add(
                new RunSteer(4, "orphan2", "u1", "user", "old", old, old));

        RunStore.RetentionResult result = store.purgeExpiredRuns(30, 30, 10);
        assertEquals(1, result.runs());
        assertTrue(result.events() >= 2);
        assertTrue(result.steers() >= 2);
        assertTrue(store.findRun(run.runId()).isEmpty());
        assertEquals(2, events(store).get("orphan").size());
        assertEquals(2, steers(store).get("orphan").size());
        assertFalse(steers(store).containsKey("orphan2"));
    }

    @Test
    void engineStatsCountsActiveStatesAndOldestQueued() {
        RunClaim running = createClaimed("u1", "chat:stats1");
        RunRecord queued = service.createRun(NewRunRequest.of("u2", "chat", "chat", "chat:stats2"));
        RunRecord paused = service.createRun(NewRunRequest.of("u3", "chat", "chat", "chat:stats3"));
        mutateRun(paused.runId(), r -> RunRecord.builder(r).status(RunStatus.PAUSED).build());
        RunRecord interrupted = service.createRun(NewRunRequest.of("u4", "chat", "chat", "chat:stats4"));
        mutateRun(interrupted.runId(), r -> RunRecord.builder(r).status(RunStatus.INTERRUPTED).build());
        mutateRun(queued.runId(), r -> RunRecord.builder(r).queuedAt(Instant.now().minusSeconds(30)).build());
        RunRecord queuedNoTime = service.createRun(NewRunRequest.of("u5", "chat", "chat", "chat:stats5"));
        mutateRun(queuedNoTime.runId(), r -> RunRecord.builder(r).queuedAt(null).build());
        RunStore.EngineStats stats = store.engineStats();
        assertEquals(2L, stats.activeByStatus().get(RunStatus.QUEUED));
        assertEquals(1L, stats.activeByStatus().get(RunStatus.RUNNING));
        assertEquals(1L, stats.activeByStatus().get(RunStatus.PAUSED));
        assertEquals(1L, stats.activeByStatus().get(RunStatus.INTERRUPTED));
        assertEquals(1L, stats.inflightRuns());
        assertTrue(stats.oldestQueuedAgeSeconds() >= 25);
        assertEquals(0, new MemoryRunStore().engineStats().activeByStatus().size());
        assertTrue(store.isLeaseHeld(running.lease()));
    }

    @Test
    void listRunsByUserFiltersCursorsAndLimits() {
        RunRecord a = service.createRun(NewRunRequest.of("u1", "chat", "chat", "chat:a"));
        RunRecord b = service.createRun(NewRunRequest.of("u1", "chat", "chat", "chat:b"));
        RunRecord c = service.createRun(NewRunRequest.of("u2", "chat", "chat", "chat:c"));
        // 固定 createdAt 顺序，避免同一毫秒内按随机 runId 倒序导致游标断言抖动
        Instant t0 = Instant.now();
        runs(store).put(a.runId(), RunRecord.builder(a).createdAt(t0).build());
        runs(store).put(b.runId(), RunRecord.builder(b).createdAt(t0.plusSeconds(1)).build());
        runs(store).put(c.runId(), RunRecord.builder(c).createdAt(t0.plusSeconds(2)).build());
        RunClaim claim = service.claim(a.runId(), "w1");
        service.finish(claim.lease(), Events.RunTermination.DONE, "done");
        assertEquals(2, store.listRunsByUser("u1", null, null, null, 0).size());
        assertEquals(1, store.listRunsByUser("u1", "chat:b", null, null, 100).size());
        assertEquals(1, store.listRunsByUser("u1", "", "queued", null, 10).size());
        assertEquals(0, store.listRunsByUser("u1", null, null, "missing", 10).size());
        assertEquals(0, store.listRunsByUser("u1", null, null, c.runId(), 10).size());
        assertEquals(1, store.listRunsByUser("u1", null, "succeeded", null, 10).size());
        assertTrue(store.listRunsByUser(null, null, null, null, 10).isEmpty());
        assertEquals(1, store.listRunsByUser("u1", null, null, b.runId(), 10).size());
        assertEquals(2, store.listRunsByUser("u1", null, null, null, 500).size());
    }

    @Test
    void usageListsInputsEventsSteersAndCandidatesCoverDefaults() {
        RunClaim claim = createClaimed("u1", "chat:misc");
        String runId = claim.run().runId();
        store.insertUsageRecords(null);
        store.insertUsageRecords(List.of());
        store.insertUsageRecords(List.of(
                UsageRecordDraft.run(runId, "u1", "chat", "chat:misc", "main", "m", 1, 2, 3, true, 0, null),
                new UsageRecordDraft(runId, "u2", "chat", "chat:misc", "compaction", "fast", "m",
                        4, 5, 9, 1, false, 1, "timeout", 1)));
        assertEquals(2, store.listUsageByRun(runId).size());
        assertTrue(store.listUsageByRun(null).isEmpty());
        assertEquals(2, store.listUsageByUser("u1", 0).size() + store.listUsageByUser("u2", 0).size());
        assertEquals(1, store.listUsageByUser("u2", 1).size());
        assertTrue(store.listUsageByUser(null, 10).isEmpty());
        assertTrue(store.findRunInput(runId).isEmpty());
        assertTrue(store.findRunByResumeOf(null).isEmpty());
        store.inTransaction(tx -> {
            tx.insertRunInput(new RunInput(runId, "hi", List.of(), null, false));
            tx.insertSteer(runId, "u1", "user", "steer-1");
            tx.appendEvents(runId, claim.run().leaseOwner(), claim.run().leaseEpoch(),
                    claim.run().attempt(), List.of(new RunEventDraft("run", "{}"),
                            new RunEventDraft("step", "{}")));
            return null;
        });
        assertTrue(store.findRunInput(runId).isPresent());
        assertEquals(2, store.listEvents(runId, 0, 0).size());
        assertEquals(1, store.listEvents(runId, 1, 10).size());
        assertEquals(1, store.listPendingSteers(runId, 0).size());
        assertTrue(store.listPendingSteers("missing", 10).isEmpty());

        mutateRun(runId, r -> RunRecord.builder(r).status(RunStatus.INTERRUPTED)
                .updatedAt(Instant.now().minusSeconds(3600)).build());
        // updateRun 会刷新 updatedAt；用反射直接写入旧时间覆盖 stale interrupted 分支
        RunRecord old = RunRecord.builder(runs(store).get(runId))
                .updatedAt(Instant.now().minusSeconds(3600)).build();
        runs(store).put(runId, old);
        assertEquals(1, store.findStaleInterruptedRunIds(60, 10).size());
        RunRecord queuedOld = service.createRun(NewRunRequest.of("u9", "chat", "chat", "chat:qold"));
        mutateRun(queuedOld.runId(), r -> RunRecord.builder(r).queuedAt(Instant.now().minusSeconds(600)).build());
        assertEquals(1, store.findStaleQueuedRunIds(60, 10).size());
        RunRecord running = claim.run();
        runs(store).put(runId, RunRecord.builder(running).status(RunStatus.RUNNING)
                .leaseExpiresAt(Instant.now().minusSeconds(30)).build());
        assertEquals(1, store.findExpiredLeaseRunIds(10).size());
        assertTrue(store.findUnfinalizedRunIds(10).isEmpty());
        RunRecord ended = RunRecord.builder(running).status(RunStatus.SUCCEEDED)
                .endedAt(Instant.now().minusSeconds(120)).build();
        runs(store).put(runId, ended);
        assertEquals(1, store.findUnfinalizedRunIds(10).size());
        runs(store).put(runId, RunRecord.builder(ended).finalizedAt(Instant.now()).build());
        assertTrue(store.findUnfinalizedRunIds(10).isEmpty());
    }
}
