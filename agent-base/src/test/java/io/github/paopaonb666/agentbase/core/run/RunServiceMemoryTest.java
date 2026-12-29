package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.InMemoryCheckpointer;
import io.github.paopaonb666.agentbase.core.llm.CircuitBreakedModelRuntime;
import io.github.paopaonb666.agentbase.core.storage.CoreStore;
import io.github.paopaonb666.agentbase.core.storage.MemoryCoreStore;
import io.github.paopaonb666.agentbase.core.storage.ThreadIndexRecord;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** MemoryRunStore + RunService 全路径单测（状态机/配额/I1/steer/resume/事件序号）。 */
class RunServiceMemoryTest {

    private MemoryRunStore store;
    private Settings settings;
    private RunService service;

    @BeforeEach
    void setUp() {
        store = new MemoryRunStore();
        settings = new Settings();
        service = new RunService(store, settings);
    }

    private RunRecord create(String userId, String threadId) {
        return service.createRun(NewRunRequest.of(userId, "chat", "chat", threadId));
    }

    private RunClaim claim(String runId) {
        return service.claim(runId, "worker-1");
    }

    private RunRecord createClaimed(String userId, String threadId) {
        RunRecord run = create(userId, threadId);
        RunClaim claimed = claim(run.runId());
        assertNotNull(claimed);
        return claimed.run();
    }

    private RunRecord interrupted(RunRecord run) {
        return store.inTransaction(tx -> {
            RunRecord locked = tx.lockRun(run.runId());
            RunRecord updated = RunRecord.builder(locked)
                    .status(RunStatus.INTERRUPTED).leaseOwner(null).leaseExpiresAt(null).build();
            tx.updateRun(updated);
            return tx.findRun(run.runId());
        });
    }

    @Test
    void createRunPersistsQueuedAndEnqueuesOutbox() {
        RunRecord run = create("u1", "chat:t1");
        assertEquals(RunStatus.QUEUED, run.status());
        assertEquals(0, run.attempt());
        assertEquals(0, run.leaseEpoch());
        assertEquals(1, run.dispatchSeq());
        assertNotNull(run.queuedAt());
        assertNotNull(run.createdAt());
        assertNotNull(run.updatedAt());
        assertEquals("chat", run.mode());
        assertEquals("main", run.profile());
        assertEquals(RunKind.INVOKE, run.kind());
        assertEquals(run, service.findRun(run.runId()).orElseThrow());
        assertEquals(List.of(run), store.listRunsByThread("chat:t1"));
        assertEquals(List.of(run), store.listOccupyingRunsByThread("chat:t1"));
        assertEquals(1, store.countOccupyingRunsByUser("u1"));
        assertTrue(store.findRunByResumeOf(run.runId()).isEmpty());
        List<RunOutboxEvent> outbox = store.listOutboxEvents();
        assertEquals(1, outbox.size());
        RunOutboxEvent event = outbox.get(0);
        assertEquals(RunDispatch.eventId(run.runId(), 1), event.eventId());
        assertEquals(RunDispatch.EVENT_TYPE, event.eventType());
        assertEquals(RunDispatch.payload(run.runId()), event.payloadJson());
        assertEquals("pending", event.status());
        assertEquals(0, event.attempts());
        assertEquals(event.createdAt(), event.availableAt());
        assertFalse(store.isThreadDeleted("chat:t1"));
        assertNull(store.inTransaction(tx -> tx.connection()));
        assertNotNull(store.inTransaction(tx -> tx.now()));
        assertTrue(store.listEvents(run.runId(), 0, 10).isEmpty());
        assertEquals(0, store.countOccupyingRunsByUser("nobody"));
    }

    @Test
    void constructorValidatesStoreAndFallsBackToDefaultSettings() {
        assertThrows(NullPointerException.class, () -> new RunService(null, settings));
        RunService bare = new RunService(store, null);
        RunRecord run = bare.createRun(NewRunRequest.of("u", "chat", "chat", "t"));
        assertEquals(RunStatus.QUEUED, run.status());
        assertEquals(store, bare.store());
    }

    @Test
    void threadExclusivityBlocksOccupyingRunsUntilTerminal() {
        RunRecord first = create("u1", "chat:t1");
        RunConflictException conflict = assertThrows(RunConflictException.class,
                () -> create("u1", "chat:t1"));
        assertEquals("thread_busy", conflict.reason());
        assertEquals(first.runId(), conflict.blockingRunId());
        assertEquals(RunStatus.QUEUED, conflict.blockingStatus());

        RunClaim claimed = claim(first.runId());
        assertThrows(RunConflictException.class, () -> create("u1", "chat:t1"));
        RunRecord paused = service.finish(claimed.lease(), Events.RunTermination.PAUSED, null);
        RunConflictException pausedConflict = assertThrows(RunConflictException.class,
                () -> create("u1", "chat:t1"));
        assertEquals(RunStatus.PAUSED, pausedConflict.blockingStatus());

        ResumeResult resumed = service.resume(first.runId());
        assertTrue(resumed.createdNewRun());
        RunConflictException afterResume = assertThrows(RunConflictException.class,
                () -> create("u1", "chat:t1"));
        assertEquals(resumed.run().runId(), afterResume.blockingRunId());

        RunClaim newClaim = claim(resumed.run().runId());
        service.finish(newClaim.lease(), Events.RunTermination.DONE, null);
        RunRecord next = create("u1", "chat:t1");
        assertEquals(RunStatus.QUEUED, next.status());

        RunRecord paused2 = create("u1", "chat:t2");
        RunClaim c2 = claim(paused2.runId());
        service.finish(c2.lease(), Events.RunTermination.PAUSED, null);
        assertEquals(RunStatus.CANCELLED, service.cancel(paused2.runId()).status());
        assertNotNull(create("u1", "chat:t2"));
    }

    @Test
    void quotaGateCountsOccupyingRunsPerUser() {
        settings.run.maxActivePerUser = 2;
        RunRecord r1 = create("u1", "chat:t1");
        RunRecord r2 = create("u1", "chat:t2");
        RunQuotaExceededException quota = assertThrows(RunQuotaExceededException.class,
                () -> create("u1", "chat:t3"));
        assertEquals("rate_limited", quota.reason());
        assertEquals(2, quota.current());
        assertEquals(2, quota.limit());
        assertEquals(2, store.countOccupyingRunsByUser("u1"));
        assertNotNull(create("u2", "chat:t9"));

        service.cancel(r1.runId());
        RunRecord r3 = create("u1", "chat:t3");
        assertEquals(2, store.countOccupyingRunsByUser("u1"));

        RunClaim claim2 = claim(r2.runId());
        service.finish(claim2.lease(), Events.RunTermination.DONE, null);
        RunClaim claim3 = claim(r3.runId());
        service.finish(claim3.lease(), Events.RunTermination.FAILED, "boom");
        assertEquals(RunStatus.QUEUED, service.findRun(r3.runId()).orElseThrow().status());

        settings.run.maxActivePerUser = 0;
        assertNotNull(create("u3", "chat:a"));
        assertNotNull(create("u3", "chat:b"));
        assertNotNull(create("u3", "chat:c"));
    }

    @Test
    void claimCasAndAttemptExhaustion() {
        RunRecord run = create("u1", "chat:t1");
        assertNull(service.claim("missing", "w"));
        RunClaim first = claim(run.runId());
        assertNotNull(first);
        assertEquals(RunStatus.RUNNING, first.run().status());
        assertEquals(1, first.run().attempt());
        assertEquals(1, first.run().leaseEpoch());
        assertEquals("worker-1", first.run().leaseOwner());
        assertNotNull(first.run().leaseExpiresAt());
        assertNotNull(first.run().heartbeatAt());
        assertNotNull(first.run().startedAt());
        assertNull(first.run().queuedAt());
        assertEquals(1, first.lease().attempt());
        assertEquals(1, first.lease().epoch());
        assertEquals("worker-1", first.lease().owner());
        assertNull(claim(run.runId()));
        assertThrows(IllegalArgumentException.class, () -> service.claim(run.runId(), ""));

        settings.run.maxAttempts = 1;
        RunRecord second = create("u1", "chat:t2");
        RunClaim c = claim(second.runId());
        RunRecord failed = service.finish(c.lease(), Events.RunTermination.FAILED, "err");
        assertEquals(RunStatus.FAILED, failed.status());
        assertEquals("run_failed", failed.errorCode());
        assertNotNull(failed.endedAt());
        assertNull(claim(second.runId()));

        RunRecord third = create("u1", "chat:t3");
        RunClaim c3 = claim(third.runId());
        assertEquals(1, c3.run().attempt());
        settings.run.maxAttempts = 1;
        RunRecord requeued = store.inTransaction(tx -> {
            RunRecord locked = tx.lockRun(third.runId());
            tx.updateRun(RunRecord.builder(locked).status(RunStatus.QUEUED).attempt(1).build());
            return tx.findRun(third.runId());
        });
        assertNull(service.claim(requeued.runId(), "worker-2"));
    }

    @Test
    void finishMapsAllTerminationsAndRetries() {
        settings.run.maxAttempts = 2;

        RunRecord done = createClaimed("u1", "chat:done");
        RunRecord doneResult = service.finish(
                new RunLease(done.runId(), "worker-1", done.leaseEpoch(), done.attempt(), null),
                Events.RunTermination.DONE, "ignored");
        assertEquals(RunStatus.SUCCEEDED, doneResult.status());
        assertEquals("done", doneResult.outcome());
        assertNull(doneResult.errorCode());
        assertNull(doneResult.errorMessage());
        assertNotNull(doneResult.endedAt());
        assertNull(doneResult.leaseOwner());
        assertNull(doneResult.leaseExpiresAt());

        RunRecord partial = createClaimed("u1", "chat:partial");
        RunRecord partialResult = service.finish(
                new RunLease(partial.runId(), "worker-1", partial.leaseEpoch(), partial.attempt(), null),
                Events.RunTermination.PARTIAL, null);
        assertEquals(RunStatus.SUCCEEDED, partialResult.status());
        assertEquals("partial", partialResult.outcome());

        RunRecord cancelled = createClaimed("u1", "chat:cancelled");
        RunRecord cancelledResult = service.finish(
                new RunLease(cancelled.runId(), "worker-1", cancelled.leaseEpoch(), cancelled.attempt(), null),
                Events.RunTermination.CANCELLED, null);
        assertEquals(RunStatus.CANCELLED, cancelledResult.status());
        assertEquals("cancelled", cancelledResult.outcome());

        RunRecord recursion = createClaimed("u1", "chat:recursion");
        RunRecord recursionResult = service.finish(
                new RunLease(recursion.runId(), "worker-1", recursion.leaseEpoch(), recursion.attempt(), null),
                Events.RunTermination.RECURSION_LIMIT, "limit");
        assertEquals(RunStatus.FAILED, recursionResult.status());
        assertEquals("recursion_limit", recursionResult.outcome());
        assertEquals("recursion_limit", recursionResult.errorCode());

        RunRecord llm = createClaimed("u1", "chat:llm");
        RunRecord llmQueued = service.finish(
                new RunLease(llm.runId(), "worker-1", llm.leaseEpoch(), llm.attempt(), null),
                Events.RunTermination.INTERNAL_ERROR,
                new CircuitBreakedModelRuntime.CircuitOpenException("open", 1), "circuit");
        assertEquals(RunStatus.QUEUED, llmQueued.status());
        assertEquals("llm_unavailable", llmQueued.outcome());
        assertEquals("llm_unavailable", llmQueued.errorCode());
        assertEquals("circuit", llmQueued.errorMessage());
        assertNull(llmQueued.endedAt());
        assertEquals(2, llmQueued.dispatchSeq());
        RunClaim llmSecond = claim(llm.runId());
        assertEquals(2, llmSecond.run().attempt());
        RunRecord llmFailed = service.finish(llmSecond.lease(), Events.RunTermination.INTERNAL_ERROR,
                new SQLException("db"), "x".repeat(600));
        assertEquals(RunStatus.FAILED, llmFailed.status());
        assertEquals("internal_error", llmFailed.outcome());
        assertEquals("internal_error", llmFailed.errorCode());
        assertEquals(512, llmFailed.errorMessage().length());

        RunRecord failed = createClaimed("u1", "chat:failed");
        RunRecord failedQueued = service.finish(
                new RunLease(failed.runId(), "worker-1", failed.leaseEpoch(), failed.attempt(), null),
                Events.RunTermination.FAILED, "first");
        assertEquals(RunStatus.QUEUED, failedQueued.status());
        assertEquals("failed", failedQueued.outcome());
        assertEquals("run_failed", failedQueued.errorCode());
        assertEquals(2, failedQueued.dispatchSeq());
        RunClaim failedSecond = claim(failed.runId());
        assertEquals(2, failedSecond.run().attempt());
        RunRecord failedFinal = service.finish(failedSecond.lease(), Events.RunTermination.FAILED, "second");
        assertEquals(RunStatus.FAILED, failedFinal.status());
        assertEquals("run_failed", failedFinal.errorCode());
        assertNotNull(failedFinal.endedAt());

        RunRecord internalNull = createClaimed("u1", "chat:null-cause");
        RunRecord internalResult = service.finish(
                new RunLease(internalNull.runId(), "worker-1", internalNull.leaseEpoch(),
                        internalNull.attempt(), null),
                Events.RunTermination.INTERNAL_ERROR, null, "no cause");
        assertEquals(RunStatus.FAILED, internalResult.status());
        assertEquals("internal_error", internalResult.errorCode());
        assertEquals("no cause", internalResult.errorMessage());
        assertNotNull(internalResult.endedAt());
        assertThrows(RunLeaseLostException.class, () -> service.finish(
                new RunLease(internalNull.runId(), "worker-1", internalNull.leaseEpoch(),
                        internalNull.attempt(), null),
                Events.RunTermination.INTERNAL_ERROR, (Throwable) null, null));
    }

    @Test
    void finishThreadBusyDecrementsAttemptAndBacksOffThenFails() {
        settings.run.busyMaxRetries = 2;
        settings.run.busyRetrySeconds = 5;
        RunRecord run = createClaimed("u1", "chat:t1");
        RunRecord busy = service.finish(
                new RunLease(run.runId(), "worker-1", run.leaseEpoch(), run.attempt(), null),
                Events.RunTermination.THREAD_BUSY, "busy");
        assertEquals(RunStatus.QUEUED, busy.status());
        assertEquals(0, busy.attempt());
        assertEquals(1, busy.busyRetries());
        assertEquals(2, busy.dispatchSeq());
        assertNull(busy.outcome());
        assertNull(busy.errorCode());
        assertNotNull(busy.queuedAt());
        assertNull(busy.leaseOwner());
        List<RunOutboxEvent> outbox = store.listOutboxEvents();
        assertEquals(2, outbox.size());
        RunOutboxEvent second = outbox.stream()
                .filter(e -> e.eventId().equals(RunDispatch.eventId(run.runId(), 2))).findFirst().orElseThrow();
        assertTrue(second.availableAt().isAfter(second.createdAt()));

        RunClaim again = claim(run.runId());
        assertEquals(1, again.run().attempt());
        RunRecord exhausted = service.finish(again.lease(), Events.RunTermination.THREAD_BUSY, "still busy");
        assertEquals(RunStatus.FAILED, exhausted.status());
        assertEquals("failed", exhausted.outcome());
        assertEquals("thread_busy", exhausted.errorCode());
        assertEquals(2, exhausted.busyRetries());
        assertEquals(0, exhausted.attempt());
        assertNotNull(exhausted.endedAt());
        assertEquals(2, store.listOutboxEvents().size());

        settings.run.busyMaxRetries = 0;
        RunRecord zero = createClaimed("u1", "chat:t2");
        RunRecord zeroResult = service.finish(
                new RunLease(zero.runId(), "worker-1", zero.leaseEpoch(), zero.attempt(), null),
                Events.RunTermination.THREAD_BUSY, null);
        assertEquals(RunStatus.FAILED, zeroResult.status());
        assertEquals("thread_busy", zeroResult.errorCode());
    }

    @Test
    void finishRejectsWrongLeaseOrMissingRun() {
        RunRecord run = createClaimed("u1", "chat:t1");
        RunLease good = new RunLease(run.runId(), "worker-1", run.leaseEpoch(), run.attempt(), null);
        assertThrows(RunLeaseLostException.class, () -> service.finish(
                new RunLease(run.runId(), "other", run.leaseEpoch(), run.attempt(), null),
                Events.RunTermination.DONE, null));
        assertThrows(RunLeaseLostException.class, () -> service.finish(
                new RunLease(run.runId(), "worker-1", run.leaseEpoch() + 1, run.attempt(), null),
                Events.RunTermination.DONE, null));
        assertThrows(RunLeaseLostException.class, () -> service.finish(
                new RunLease("missing", "worker-1", 1, 1, null),
                Events.RunTermination.DONE, null));
        assertEquals(RunStatus.RUNNING, service.findRun(run.runId()).orElseThrow().status());
        service.finish(good, Events.RunTermination.DONE, null);
        assertThrows(RunLeaseLostException.class, () -> service.finish(good,
                Events.RunTermination.DONE, null));
    }

    @Test
    void cancelSemanticsAcrossStates() {
        RunRecord queued = create("u1", "chat:q");
        RunRecord cancelled = service.cancel(queued.runId());
        assertEquals(RunStatus.CANCELLED, cancelled.status());
        assertEquals("cancelled", cancelled.outcome());
        assertNotNull(cancelled.endedAt());
        assertNotNull(cancelled.cancelRequestedAt());
        assertEquals(cancelled, service.cancel(queued.runId()));
        assertNull(claim(queued.runId()));
        assertEquals(cancelled, service.cancel(queued.runId(), "u1"));
        assertThrows(RunNotFoundException.class, () -> service.cancel(queued.runId(), "u2"));
        assertThrows(RunNotFoundException.class, () -> service.cancel("missing"));
        RunRecord succeeded = createClaimed("u1", "chat:ok");
        service.finish(new RunLease(succeeded.runId(), "worker-1", succeeded.leaseEpoch(),
                succeeded.attempt(), null), Events.RunTermination.DONE, null);
        RunConflictException terminal = assertThrows(RunConflictException.class,
                () -> service.cancel(succeeded.runId(), "u1"));
        assertEquals("run_conflict", terminal.reason());

        RunRecord running = createClaimed("u1", "chat:r");
        RunRecord cancelRequested = service.cancel(running.runId());
        assertEquals(RunStatus.RUNNING, cancelRequested.status());
        assertNotNull(cancelRequested.cancelRequestedAt());
        RunRecord repeated = service.cancel(running.runId());
        assertEquals(cancelRequested.cancelRequestedAt(), repeated.cancelRequestedAt());
        service.finish(new RunLease(running.runId(), "worker-1", running.leaseEpoch(),
                running.attempt(), null), Events.RunTermination.CANCELLED, null);

        RunRecord paused = createClaimed("u1", "chat:p");
        service.finish(new RunLease(paused.runId(), "worker-1", paused.leaseEpoch(),
                paused.attempt(), null), Events.RunTermination.PAUSED, null);
        assertEquals(RunStatus.CANCELLED, service.cancel(paused.runId()).status());

        RunRecord interruptedRun = createClaimed("u1", "chat:i");
        interrupted(interruptedRun);
        assertEquals(RunStatus.CANCELLED, service.cancel(interruptedRun.runId()).status());
    }

    @Test
    void resumePausedCreatesNewRunAndInterruptedRequeuesSameRun() {
        settings.run.maxActivePerUser = 1;
        RunRecord paused = createClaimed("u1", "chat:p");
        service.finish(new RunLease(paused.runId(), "worker-1", paused.leaseEpoch(),
                paused.attempt(), null), Events.RunTermination.PAUSED, null);
        assertThrows(RunNotFoundException.class, () -> service.resume(paused.runId(), "u2"));
        assertThrows(RunNotFoundException.class, () -> service.resume("missing"));
        ResumeResult resumed = service.resume(paused.runId());
        assertTrue(resumed.createdNewRun());
        assertEquals(RunStatus.RESUMED, resumed.source().status());
        assertEquals("resumed", resumed.source().outcome());
        assertNotNull(resumed.source().endedAt());
        assertEquals(resumed.run().runId(), resumed.source().consumedByRunId());
        assertNull(resumed.source().leaseOwner());
        assertEquals(RunStatus.QUEUED, resumed.run().status());
        assertEquals(RunKind.RESUME, resumed.run().kind());
        assertEquals(paused.runId(), resumed.run().resumeOf());
        assertEquals(0, resumed.run().attempt());
        assertEquals(1, resumed.run().dispatchSeq());
        assertEquals(resumed.run(), store.findRunByResumeOf(paused.runId()).orElseThrow());
        assertEquals(1, store.countOccupyingRunsByUser("u1"));
        assertThrows(RunConflictException.class, () -> service.resume(paused.runId()));
        assertThrows(RunConflictException.class, () -> service.resume(resumed.run().runId()));
        settings.run.maxActivePerUser = 3;

        RunRecord interruptedRun = createClaimed("u1", "chat:i");
        interrupted(interruptedRun);
        ResumeResult requeued = service.resume(interruptedRun.runId());
        assertFalse(requeued.createdNewRun());
        assertEquals(RunStatus.QUEUED, requeued.run().status());
        assertEquals(1, requeued.run().attempt());
        assertEquals(2, requeued.run().dispatchSeq());
        assertNotNull(requeued.run().queuedAt());
        assertNull(requeued.run().outcome());
        assertNull(requeued.run().errorCode());
        RunClaim claimedAgain = claim(interruptedRun.runId());
        assertEquals(2, claimedAgain.run().attempt());
        assertEquals(2, claimedAgain.run().leaseEpoch());

        settings.run.maxAttempts = 1;
        RunRecord interruptedMax = createClaimed("u1", "chat:imax");
        interrupted(interruptedMax);
        RunConflictException max = assertThrows(RunConflictException.class,
                () -> service.resume(interruptedMax.runId()));
        assertEquals("max_attempts", max.reason());
    }

    @Test
    void steerRulesQueueLimitAndConsumption() {
        RunRecord queued = create("u1", "chat:q");
        assertThrows(RunConflictException.class, () -> service.steer(queued.runId(), "u1", "hi"));
        RunClaim claimed = claim(queued.runId());
        assertThrows(RunNotFoundException.class, () -> service.steer(queued.runId(), "u2", "hi"));
        assertThrows(RunNotFoundException.class, () -> service.steer("missing", "u1", "hi"));
        assertThrows(IllegalArgumentException.class, () -> service.steer(queued.runId(), "u1", "bad", "hi"));
        assertThrows(IllegalArgumentException.class, () -> service.steer(queued.runId(), "u1", null));
        assertThrows(IllegalArgumentException.class, () -> service.steer(queued.runId(), "", "hi"));

        RunSteer first = service.steer(queued.runId(), "u1", "hello");
        assertEquals("user", first.kind());
        assertEquals(1, first.id());
        RunSteer second = service.steer(queued.runId(), "u1", "system", "note");
        assertEquals("system", second.kind());
        for (int i = 0; i < 14; i++) {
            service.steer(queued.runId(), "u1", "fill-" + i);
        }
        RunQuotaExceededException full = assertThrows(RunQuotaExceededException.class,
                () -> service.steer(queued.runId(), "u1", "overflow"));
        assertEquals("rate_limited", full.reason());
        assertEquals(16, full.current());
        assertEquals(16, full.limit());
        assertEquals(16, store.listPendingSteers(queued.runId(), 100).size());
        assertEquals(16L, (long) store.inTransaction(tx -> tx.countPendingSteers(queued.runId())));
        List<RunSteer> locked = store.inTransaction(tx -> tx.lockPendingSteers(queued.runId(), 5));
        assertEquals(5, locked.size());
        assertEquals(0, (int) store.inTransaction(tx -> tx.markSteersConsumed(List.of())));
        int consumed = store.inTransaction(tx -> tx.markSteersConsumed(locked.stream().map(RunSteer::id).toList()));
        assertEquals(5, consumed);
        assertEquals(11, store.listPendingSteers(queued.runId(), 100).size());
        assertEquals(0, (int) store.inTransaction(tx -> tx.markSteersConsumed(List.of(999L))));
        assertNotNull(service.steer(queued.runId(), "u1", "after-consume"));

        service.finish(claimed.lease(), Events.RunTermination.DONE, null);
        assertThrows(RunConflictException.class, () -> service.steer(queued.runId(), "u1", "late"));
    }

    @Test
    void appendEventsFencesAndAllocatesContiguousSeq() {
        RunRecord run = createClaimed("u1", "chat:t1");
        List<Long> seqs = store.inTransaction(tx -> tx.appendEvents(run.runId(), "worker-1",
                run.leaseEpoch(), run.attempt(), List.of(
                        new RunEventDraft("step", "{\"type\":\"step\"}"),
                        new RunEventDraft("delta", "{\"type\":\"delta\"}"))));
        assertEquals(List.of(1L, 2L), seqs);
        assertEquals(2, store.findRun(run.runId()).orElseThrow().lastSeq());
        assertEquals(2, store.listEvents(run.runId(), 0, 10).size());
        assertEquals(1, store.listEvents(run.runId(), 1, 10).size());
        assertEquals(0, store.listEvents(run.runId(), 2, 10).size());
        assertEquals(2, store.listEvents(run.runId(), 0, 0).size());
        RunEventRecord event = store.listEvents(run.runId(), 0, 10).get(0);
        assertEquals("step", event.eventType());
        assertEquals(1, event.attempt());
        assertNotNull(event.createdAt());

        assertThrows(RunLeaseLostException.class, () -> store.inTransaction(tx -> tx.appendEvents(
                run.runId(), "other", run.leaseEpoch(), run.attempt(),
                List.of(new RunEventDraft("step", "{}")))));
        assertThrows(RunLeaseLostException.class, () -> store.inTransaction(tx -> tx.appendEvents(
                run.runId(), "worker-1", run.leaseEpoch() + 1, run.attempt(),
                List.of(new RunEventDraft("step", "{}")))));
        assertEquals(List.of(), store.inTransaction(tx -> tx.appendEvents(run.runId(), "bad", 99,
                run.attempt(), List.of())));

        store.inTransaction(tx -> {
            RunRecord locked = tx.lockRun(run.runId());
            tx.updateRun(RunRecord.builder(locked).status(RunStatus.SUCCEEDED).build());
            return null;
        });
        assertThrows(RunLeaseLostException.class, () -> store.inTransaction(tx -> tx.appendEvents(
                run.runId(), "worker-1", run.leaseEpoch(), run.attempt(),
                List.of(new RunEventDraft("step", "{}")))));
    }

    @Test
    void threadDeletionWritesTombstoneCancelsRunsAndDeletesState() {
        MemoryCoreStore coreStore = new MemoryCoreStore();
        InMemoryCheckpointer checkpointer = new InMemoryCheckpointer();
        coreStore.claimThreadIndex(ThreadIndexRecord.create("chat:t1", "u1", "chat", "标题"));
        checkpointer.put("chat:t1", new GraphState());
        checkpointer.put("chat:t1@chat", new GraphState());
        RunRecord run = createClaimed("u1", "chat:t1");
        ThreadDeletionService deletion = new ThreadDeletionService(store, checkpointer, coreStore);
        ThreadDeletionResult result = deletion.deleteThread("chat:t1", List.of("chat:t1@chat"));
        assertEquals("chat:t1", result.threadId());
        assertEquals(List.of(run.runId()), result.cancelledRunIds());
        assertTrue(store.isThreadDeleted("chat:t1"));
        RunRecord after = store.findRun(run.runId()).orElseThrow();
        assertEquals(RunStatus.CANCELLED, after.status());
        assertEquals("cancelled", after.outcome());
        assertNotNull(after.cancelRequestedAt());
        assertNotNull(after.endedAt());
        assertNull(after.leaseOwner());
        assertNull(checkpointer.get("chat:t1"));
        assertNull(checkpointer.get("chat:t1@chat"));
        assertNull(coreStore.getThreadIndex("chat:t1"));

        ThreadDeletionResult again = deletion.deleteThread("chat:t1");
        assertTrue(again.cancelledRunIds().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> deletion.deleteThread(""));
        assertThrows(IllegalArgumentException.class, () -> deletion.deleteThread(null));
        ThreadDeletionService bare = new ThreadDeletionService(store, null, null);
        assertTrue(bare.deleteThread("chat:no-state").cancelledRunIds().isEmpty());
    }

    @Test
    void runStoreFactoryAndClose() {
        Settings mem = Settings.load(Map.of("ENV", "development", "CHECKPOINTER_BACKEND", "memory"), null);
        RunStore memory = RunStores.build(mem);
        assertTrue(memory instanceof MemoryRunStore);
        memory.close();
        Settings mysql = Settings.load(Map.of("ENV", "development", "CHECKPOINTER_BACKEND", "mysql"), null);
        RunStore mysqlStore = RunStores.build(mysql);
        assertTrue(mysqlStore instanceof MysqlRunStore);
        mysqlStore.close();
        Settings bogus = Settings.load(Map.of("ENV", "development"), null);
        bogus.checkpointer.backend = "bogus";
        assertNull(RunStores.build(bogus));
        assertNull(RunStores.build(null));
        store.close();
        assertNotNull(new RunConflictException("r", "m"));
    }
}
