package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W2 Finalizer：claim token、幂等 finalized_at、仅成功终态压缩、墓碑跳过树/捕获。 */
class RunFinalizerTest {

    private MemoryRunStore store;
    private RunService service;

    @BeforeEach
    void setUp() {
        store = new MemoryRunStore();
        service = new RunService(store, Settings.load(Map.of("ENV", "development"), null));
    }

    private RunRecord finish(String outcome, Events.RunTermination termination) {
        RunRecord run = service.createRun(NewRunRequest.of("u1", "chat", "chat", "chat:t1"));
        RunClaim claim = service.claim(run.runId(), "w1");
        return service.finish(claim.lease(), termination, outcome);
    }

    @Test
    void finalizesSuccessOnceAndRunsHooksOnlyForSucceeded() {
        AtomicInteger tree = new AtomicInteger();
        AtomicInteger capture = new AtomicInteger();
        AtomicInteger compaction = new AtomicInteger();
        RunFinalizer finalizer = new RunFinalizer(store, r -> tree.incrementAndGet(),
                r -> capture.incrementAndGet(), r -> compaction.incrementAndGet());
        RunRecord done = finish("done", Events.RunTermination.DONE);
        assertTrue(finalizer.finalizeRun(done.runId()));
        assertFalse(finalizer.finalizeRun(done.runId()), "二次调用幂等");
        assertEquals(1, tree.get());
        assertEquals(1, capture.get());
        assertEquals(1, compaction.get());
        RunRecord stored = store.findRun(done.runId()).orElseThrow();
        assertNotNull(stored.finalizedAt());
        assertNotNull(stored.finalizerClaimToken());
    }

    @Test
    void failedRunSkipsCompactionAndPausedRunIsNotFinalized() {
        AtomicInteger compaction = new AtomicInteger();
        RunFinalizer finalizer = new RunFinalizer(store, null, null,
                r -> compaction.incrementAndGet());
        RunRecord failed = finish("failed", Events.RunTermination.FAILED);
        // maxAttempts=3 → finish(FAILED) 首轮是 queued 重排，不写 ended_at
        assertFalse(finalizer.finalizeRun(failed.runId()), "queued 重排不触发 Finalizer");
        RunClaim claim = service.claim(failed.runId(), "w2");
        RunRecord dead = service.finish(claim.lease(), Events.RunTermination.FAILED, "x");
        assertEquals(RunStatus.QUEUED, dead.status());
        RunClaim claim2 = service.claim(failed.runId(), "w3");
        RunRecord finalFailed = service.finish(claim2.lease(), Events.RunTermination.FAILED, "x");
        assertEquals(RunStatus.FAILED, finalFailed.status());
        assertTrue(finalizer.finalizeRun(failed.runId()));
        assertEquals(0, compaction.get(), "失败终态不压缩");
    }

    @Test
    void activeClaimBlocksSecondFinalizerUntilStale() {
        RunFinalizer[] second = new RunFinalizer[1];
        AtomicInteger tree = new AtomicInteger();
        RunFinalizer first = new RunFinalizer(store, r -> {
            tree.incrementAndGet();
            assertFalse(second[0].finalizeRun(r.runId()), "claim 未过期时另一实例不得并发收尾");
        }, null, null);
        second[0] = new RunFinalizer(store, r -> tree.incrementAndGet(), null, null);
        RunRecord done = finish("done", Events.RunTermination.DONE);
        assertTrue(first.finalizeRun(done.runId()));
        assertEquals(1, tree.get());
    }

    @Test
    void tombstoneSkipsTreeAndCaptureButStillFinalizes() {
        AtomicInteger tree = new AtomicInteger();
        AtomicInteger capture = new AtomicInteger();
        RunFinalizer finalizer = new RunFinalizer(store, r -> tree.incrementAndGet(),
                r -> capture.incrementAndGet(), null);
        RunRecord done = finish("done", Events.RunTermination.DONE);
        store.inTransaction(tx -> {
            tx.insertThreadDeletion(done.threadId());
            return null;
        });
        assertTrue(finalizer.finalizeRun(done.runId()));
        assertEquals(0, tree.get());
        assertEquals(0, capture.get());
        assertNotNull(store.findRun(done.runId()).orElseThrow().finalizedAt());
    }
}
