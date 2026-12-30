package io.github.paopaonb666.agentbase.core.run;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** RunStore/RunTx 接口默认实现契约：默认空结果、禁用能力显式抛错、批量计量空批无操作。 */
class RunStoreDefaultsTest {

    private static final class MinimalStore implements RunStore {
        @Override public <T> T inTransaction(Function<RunTx, T> work) { return work.apply(new MinimalTx()); }
        @Override public Optional<RunRecord> findRun(String runId) { return Optional.empty(); }
        @Override public List<RunRecord> listRunsByThread(String threadId) { return List.of(); }
        @Override public List<RunRecord> listOccupyingRunsByThread(String threadId) { return List.of(); }
        @Override public long countOccupyingRunsByUser(String userId) { return 0; }
        @Override public Optional<RunRecord> findRunByResumeOf(String resumeOf) { return Optional.empty(); }
        @Override public List<RunEventRecord> listEvents(String runId, long afterSeq, int limit) { return List.of(); }
        @Override public List<RunSteer> listPendingSteers(String runId, int limit) { return List.of(); }
        @Override public List<RunOutboxEvent> listOutboxEvents() { return List.of(); }
        @Override public boolean isThreadDeleted(String threadId) { return false; }
        @Override public void close() { }
    }

    private static final class MinimalTx implements RunTx {
        @Override public Connection connection() { return null; }
        @Override public Instant now() { return Instant.now(); }
        @Override public RunRecord findRun(String runId) { return null; }
        @Override public RunRecord lockRun(String runId) { return null; }
        @Override public void lockThreadIndex(String threadId) { }
        @Override public void lockUserGuard(String userId) { }
        @Override public List<RunRecord> listOccupyingRunsByThread(String threadId) { return List.of(); }
        @Override public List<RunRecord> listOccupyingRunsByUser(String userId) { return List.of(); }
        @Override public void insertRun(RunInsert run) { }
        @Override public void updateRun(RunRecord run) { }
        @Override public String enqueueDispatch(String runId, long delaySeconds) { return "e"; }
        @Override public List<Long> appendEvents(String runId, String owner, long epoch, int attempt,
                                                List<RunEventDraft> events) { return List.of(); }
        @Override public long insertSteer(String runId, String userId, String kind, String content) { return 0; }
        @Override public long countPendingSteers(String runId) { return 0; }
        @Override public List<RunSteer> lockPendingSteers(String runId, int limit) { return List.of(); }
        @Override public int markSteersConsumed(List<Long> ids) { return 0; }
        @Override public void insertThreadDeletion(String threadId) { }
        @Override public boolean isThreadDeleted(String threadId) { return false; }
    }

    @Test
    void storeDefaultsReturnEmptyAndUnsupportedHeartbeatFailsLoudly() {
        RunStore store = new MinimalStore();
        RunLease lease = new RunLease("r", "owner", 1, 1, Instant.now().plusSeconds(10));
        assertThrows(UnsupportedOperationException.class, () -> store.heartbeat(lease, 30));
        assertFalse(store.isLeaseHeld(lease));
        assertTrue(store.listUsageByRun("r").isEmpty());
        assertTrue(store.listUsageByUser("u", 10).isEmpty());
        assertTrue(store.claimOutboxBatch("i", 5).isEmpty());
        assertEquals(0, store.resetStaleOutboxInflight(120));
        assertFalse(store.markOutboxPublished("e", "i"));
        assertEquals(0, store.markOutboxFailure("e", "i"));
        assertEquals(new RunStore.OutboxStats(0, 0, 0, 0), store.outboxStats());
        assertTrue(store.findExpiredLeaseRunIds(5).isEmpty());
        assertTrue(store.findStaleQueuedRunIds(60, 5).isEmpty());
        assertTrue(store.findStaleInterruptedRunIds(60, 5).isEmpty());
        assertEquals(new RunStore.RetentionResult(0, 0, 0), store.purgeExpiredRuns(30, 30, 10));
        assertTrue(store.findUnfinalizedRunIds(5).isEmpty());
        store.insertUsageRecords(null);
        store.insertUsageRecords(List.of());
        assertThrows(UnsupportedOperationException.class,
                () -> store.insertUsageRecords(List.of(UsageRecordDraft.run(
                        "r", "u", "chat", "t", "main", "m", 1, 2, 3, true, 0, null))));
        assertTrue(store.findRunInput("r").isEmpty());
        assertTrue(store.listRunsByUser("u", null, null, null, 10).isEmpty());
        assertEquals(new RunStore.EngineStats(Map.of(), 0, 0), store.engineStats());
        store.close();
    }

    @Test
    void txDefaultsPruneZeroAndUnsupportedInputAndBatchUsage() {
        RunTx tx = new MinimalTx();
        assertEquals(0, tx.pruneRunEvents("r", 100));
        assertThrows(UnsupportedOperationException.class,
                () -> tx.insertRunInput(new RunInput("r", "m", List.of(), null, false)));
        tx.insertUsageRecords(null);
        tx.insertUsageRecords(List.of());
        assertThrows(UnsupportedOperationException.class,
                () -> tx.insertUsageRecords(List.of(UsageRecordDraft.run(
                        "r", "u", "chat", "t", "main", "m", 1, 2, 3, true, 0, null))));
    }
}
