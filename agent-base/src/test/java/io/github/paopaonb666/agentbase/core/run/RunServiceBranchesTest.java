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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** RunService 边界分支：入参校验、ledger 缺省字段、fail/yield/reap/expire/resend 与 steer/resume 冲突。 */
class RunServiceBranchesTest {

    private MemoryRunStore store;
    private RunService service;
    private Settings settings;

    @BeforeEach
    void setUp() {
        settings = Settings.load(Map.of("ENV", "development"), null);
        store = new MemoryRunStore();
        service = new RunService(store, settings);
    }

    @SuppressWarnings("unchecked")
    private Map<String, RunRecord> runs() {
        try {
            Field stateField = MemoryRunStore.class.getDeclaredField("state");
            stateField.setAccessible(true);
            Object state = stateField.get(store);
            Field f = state.getClass().getDeclaredField("runs");
            f.setAccessible(true);
            return (Map<String, RunRecord>) f.get(state);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private RunClaim createClaimed(String user, String thread) {
        RunRecord run = service.createRun(NewRunRequest.of(user, "chat", "chat", thread));
        return service.claim(run.runId(), "w1");
    }

    @Test
    void createAndClaimValidateInputsAndConflicts() {
        NewRunRequest req = NewRunRequest.of("u1", "chat", "chat", "chat:c1");
        RunInput wrong = new RunInput("other-run", "hi", List.of(), null, false);
        assertThrows(IllegalArgumentException.class, () -> service.createRun(req, wrong));
        service.createRun(req, new RunInput(req.runId(), "hi", List.of(), null, false));
        assertThrows(RunConflictException.class, () -> service.createRun(req));
        assertThrows(IllegalArgumentException.class, () -> service.claim(req.runId(), null));
        assertThrows(IllegalArgumentException.class, () -> service.claim(req.runId(), ""));
        assertNull(service.claim("missing", "w1"));
        RunClaim claim = service.claim(req.runId(), "w1");
        assertNotNull(claim);
        assertNull(service.claim(req.runId(), "w1"));
        settings.run.maxAttempts = 0;
        RunRecord r2 = service.createRun(NewRunRequest.of("u2", "chat", "chat", "chat:c2"));
        assertNull(service.claim(r2.runId(), "w1"));
    }

    @Test
    void finishWithLedgerNullFieldsAndTerminalMessages() {
        settings.run.eventsPruneKeep = 1;
        RunClaim claim = createClaimed("u1", "chat:ledger");
        UsageLedger ledger = new UsageLedger();
        ledger.record(new UsageRecordDraft(null, null, null, null, "run", "main", "m",
                1, 2, 3, 1, true, 0, null, 0));
        ledger.record(new UsageRecordDraft("r-other", "u2", "mod", "th", "run", "fast", "m2",
                4, 5, 9, 2, false, 1, "timeout", 5));
        RunRecord done = service.finish(claim.lease(), Events.RunTermination.DONE, null, null, ledger);
        assertEquals(2, done.llmCalls());
        assertEquals(5, done.promptTokens());
        assertEquals(7, done.completionTokens());
        assertEquals(1, store.listUsageByRun(done.runId()).size());
        assertTrue(done.eventsPrunedBeforeSeq() >= 0);

        // CANCELLED: errorCode/errorMessage null 的 terminalEvents 分支
        RunClaim claim2 = createClaimed("u1", "chat:cancel-msg");
        RunRecord cancelled = service.finish(claim2.lease(), Events.RunTermination.CANCELLED, null);
        assertEquals("cancelled", cancelled.outcome());
        // INTERNAL_ERROR 不可重试 + message null
        RunClaim claim3 = createClaimed("u1", "chat:internal");
        RunRecord failed = service.finish(claim3.lease(), Events.RunTermination.INTERNAL_ERROR,
                new IllegalArgumentException("bad"), null);
        assertEquals(RunStatus.FAILED, failed.status());
        // PAUSED 无终态事件
        RunClaim claim4 = createClaimed("u1", "chat:pause-nomsg");
        RunRecord paused = service.finish(claim4.lease(), Events.RunTermination.PAUSED, null);
        assertEquals(RunStatus.PAUSED, paused.status());
        // 空 ledger snapshot 不写 usage
        RunClaim claim5 = createClaimed("u1", "chat:empty-ledger");
        RunRecord done2 = service.finish(claim5.lease(), Events.RunTermination.DONE, null, null,
                new UsageLedger());
        assertEquals(0, done2.llmCalls());
    }

    @Test
    void failValidatesLeaseAndWritesTerminalEvent() {
        RunClaim claim = createClaimed("u1", "chat:fail");
        assertThrows(RunLeaseLostException.class, () -> service.fail(
                new RunLease("missing", "w1", 1, 1, null), RunErrorCode.CURSOR_NODE_REMOVED, "x"));
        assertThrows(RunLeaseLostException.class, () -> service.fail(
                new RunLease(claim.run().runId(), "other", claim.lease().epoch(), 1, null),
                RunErrorCode.CURSOR_NODE_REMOVED, "x"));
        RunRecord failed = service.fail(claim.lease(), RunErrorCode.CURSOR_NODE_REMOVED, "");
        assertEquals(RunStatus.FAILED, failed.status());
        assertEquals(RunErrorCode.CURSOR_NODE_REMOVED.wire(), failed.errorCode());
        assertNull(failed.leaseOwner());
        assertNotNull(failed.endedAt());
    }

    @Test
    void yieldRunRejectsWrongLeaseAndDecrementsAttempt() {
        RunClaim claim = createClaimed("u1", "chat:yield");
        assertThrows(RunLeaseLostException.class, () -> service.yieldRun(
                new RunLease("missing", "w1", 1, 1, null)));
        assertThrows(RunLeaseLostException.class, () -> service.yieldRun(
                new RunLease(claim.run().runId(), "other", claim.lease().epoch(), 1, null)));
        assertThrows(RunLeaseLostException.class, () -> service.yieldRun(
                new RunLease(claim.run().runId(), "w1", claim.lease().epoch() + 1, 1, null)));
        RunRecord yielded = service.yieldRun(claim.lease());
        assertEquals(RunStatus.QUEUED, yielded.status());
        assertEquals(0, yielded.attempt());
        assertNull(yielded.leaseOwner());
        assertNull(yielded.errorCode());
        // attempt=0 再 yield 不会变负
        RunClaim claim2 = service.claim(claim.run().runId(), "w2");
        assertEquals(1, claim2.run().attempt());
        RunRecord yielded2 = service.yieldRun(claim2.lease());
        assertEquals(0, yielded2.attempt());
    }

    @Test
    void reapExpiredLeaseCoversTakeoverInterruptedMaxAndNoOps() {
        assertFalse(service.reapExpiredLease("missing", true));
        RunRecord queued = service.createRun(NewRunRequest.of("u1", "chat", "chat", "chat:reap-q"));
        assertFalse(service.reapExpiredLease(queued.runId(), true));

        RunClaim claim = createClaimed("u1", "chat:reap");
        assertFalse(service.reapExpiredLease(claim.run().runId(), true), "租约未过期");
        // leaseExpiresAt=null 视作过期
        RunRecord noExpiry = RunRecord.builder(runs().get(claim.run().runId()))
                .leaseExpiresAt(null).build();
        runs().put(noExpiry.runId(), noExpiry);
        assertTrue(service.reapExpiredLease(noExpiry.runId(), false));
        assertEquals(RunStatus.INTERRUPTED,
                store.findRun(noExpiry.runId()).orElseThrow().status());

        // autoTakeover=true → queued + 新 dispatch
        RunClaim claim2 = createClaimed("u2", "chat:reap2");
        RunRecord expired2 = RunRecord.builder(runs().get(claim2.run().runId()))
                .leaseExpiresAt(Instant.now().minusSeconds(10)).build();
        runs().put(expired2.runId(), expired2);
        assertTrue(service.reapExpiredLease(expired2.runId(), true));
        assertEquals(RunStatus.QUEUED, store.findRun(expired2.runId()).orElseThrow().status());

        // attempt 耗尽 → failed/max_attempts
        settings.run.maxAttempts = 1;
        RunClaim claim3 = createClaimed("u3", "chat:reap3");
        RunRecord expired3 = RunRecord.builder(runs().get(claim3.run().runId()))
                .leaseExpiresAt(Instant.now().minusSeconds(10)).build();
        runs().put(expired3.runId(), expired3);
        assertTrue(service.reapExpiredLease(expired3.runId(), true));
        RunRecord maxFailed = store.findRun(expired3.runId()).orElseThrow();
        assertEquals(RunStatus.FAILED, maxFailed.status());
        assertEquals(RunErrorCode.MAX_ATTEMPTS.wire(), maxFailed.errorCode());
    }

    @Test
    void expireInterruptedAndResendStaleQueuedCoverGuards() {
        assertFalse(service.expireInterrupted("missing", 60));
        RunRecord queued = service.createRun(NewRunRequest.of("u1", "chat", "chat", "chat:exp-q"));
        assertFalse(service.expireInterrupted(queued.runId(), 60));

        RunClaim claim = createClaimed("u1", "chat:exp");
        RunRecord interrupted = RunRecord.builder(runs().get(claim.run().runId()))
                .status(RunStatus.INTERRUPTED).updatedAt(Instant.now()).build();
        runs().put(interrupted.runId(), interrupted);
        assertFalse(service.expireInterrupted(interrupted.runId(), 60), "未过 TTL");
        RunRecord oldInterrupted = RunRecord.builder(interrupted)
                .updatedAt(Instant.now().minusSeconds(120)).build();
        runs().put(interrupted.runId(), oldInterrupted);
        assertTrue(service.expireInterrupted(interrupted.runId(), 60));
        RunRecord expired = store.findRun(interrupted.runId()).orElseThrow();
        assertEquals(RunStatus.FAILED, expired.status());
        assertEquals(RunErrorCode.INTERRUPTED_EXPIRED.wire(), expired.errorCode());
        RunRecord nullUpdated = RunRecord.builder(interrupted).updatedAt(null).build();
        runs().put("null-updated", nullUpdated);
        assertFalse(service.expireInterrupted("null-updated", 60));

        assertFalse(service.resendStaleQueued("missing", 60));
        RunClaim running = createClaimed("u2", "chat:resend-r");
        assertFalse(service.resendStaleQueued(running.run().runId(), 60));
        assertFalse(service.resendStaleQueued(queued.runId(), 60), "刚创建未 stale");
        RunRecord staleQueued = RunRecord.builder(runs().get(queued.runId()))
                .queuedAt(Instant.now().minusSeconds(120)).build();
        runs().put(queued.runId(), staleQueued);
        assertTrue(service.resendStaleQueued(queued.runId(), 60));
        assertEquals(2, store.findRun(queued.runId()).orElseThrow().dispatchSeq());
        RunRecord nullQueuedAt = RunRecord.builder(staleQueued).queuedAt(null)
                .createdAt(Instant.now().minusSeconds(120)).build();
        runs().put(queued.runId(), nullQueuedAt);
        assertTrue(service.resendStaleQueued(queued.runId(), 60));
        RunRecord nullBoth = RunRecord.builder(nullQueuedAt).createdAt(null).build();
        runs().put("null-both", nullBoth);
        assertFalse(service.resendStaleQueued("null-both", 60));
    }

    @Test
    void steerAndResumeConflictBranches() {
        RunClaim claim = createClaimed("u1", "chat:steer");
        String runId = claim.run().runId();
        RunSteer defaultKind = service.steer(runId, "u1", null, "hello");
        assertEquals("user", defaultKind.kind());
        RunSteer emptyKind = service.steer(runId, "u1", "", "hello2");
        assertEquals("user", emptyKind.kind());
        RunSteer emptyContent = service.steer(runId, "u1", "user", "");
        assertEquals("", emptyContent.content());

        // paused run with consumedByRunId → cancel/resume conflict
        RunRecord paused = service.createRun(NewRunRequest.of("u2", "chat", "chat", "chat:pcons"));
        RunClaim pausedClaim = service.claim(paused.runId(), "w2");
        service.finish(pausedClaim.lease(), Events.RunTermination.PAUSED, null);
        RunRecord consumed = RunRecord.builder(runs().get(paused.runId()))
                .consumedByRunId("consumer-1").build();
        runs().put(paused.runId(), consumed);
        RunConflictException cancelConflict = assertThrows(RunConflictException.class,
                () -> service.cancel(paused.runId(), "u2"));
        assertEquals("run_conflict", cancelConflict.reason());
        RunConflictException resumeConflict = assertThrows(RunConflictException.class,
                () -> service.resume(paused.runId(), "u2"));
        assertEquals("run_conflict", resumeConflict.reason());
        assertThrows(RunNotFoundException.class, () -> service.resume(paused.runId(), "u1"));
        // resume on running state → run_conflict
        assertThrows(RunConflictException.class, () -> service.resume(runId));
        // finish on non-running / wrong epoch
        assertThrows(RunLeaseLostException.class, () -> service.finish(
                new RunLease(runId, "w1", claim.lease().epoch() + 5, 1, null),
                Events.RunTermination.DONE, null));
        List<RunSteer> steers = store.listPendingSteers(runId, 10);
        assertEquals(3, steers.size());
    }
}
