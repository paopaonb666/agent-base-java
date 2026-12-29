package io.github.paopaonb666.agentbase.core.llm;

import io.github.paopaonb666.agentbase.core.run.MemoryRunStore;
import io.github.paopaonb666.agentbase.core.run.RunStore;
import io.github.paopaonb666.agentbase.core.run.UsageRecord;
import io.github.paopaonb666.agentbase.core.run.UsageRecordDraft;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/** W5 T9：UsageRecorder 定时批刷、队列丢弃、窗口化健康自愈、关闭 drain 与归属路由。 */
class UsageRecorderTest {

    private static UsageRecordDraft draft(String userId, String source) {
        return new UsageRecordDraft(null, userId, "chat", "chat:t1", source, "main", "m",
                10, 5, 15, 20, true, 0, null, 0);
    }

    private static void await(java.util.function.BooleanSupplier condition, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean(), "条件在 " + timeoutMs + "ms 内未满足");
    }

    @Test
    void periodicFlushWritesRecordsAndHealthy() throws Exception {
        MemoryRunStore store = new MemoryRunStore();
        try (UsageRecorder recorder = new UsageRecorder(store, true, 30, 10, 100, 60)) {
            recorder.offer(draft("u1", "memory_capture"));
            recorder.offer(draft("u1", "compaction"));
            recorder.offer(draft("u1", "internal"));
            await(() -> store.listUsageByUser("u1", 10).size() == 3, 2_000);
            UsageRecorder.Stats stats = recorder.stats();
            assertEquals(3, stats.flushedRecords());
            assertEquals(0, stats.droppedTotal());
            assertEquals(0, stats.queued());
            assertTrue(stats.healthy());
            assertTrue(recorder.healthy());
            String metrics = recorder.renderMetrics();
            assertTrue(metrics.contains("usage_records_flushed_total 3"));
            assertTrue(metrics.contains("usage_healthy 1"));
        }
    }

    @Test
    void queueOverflowDropsAndFailureDegradesThenWindowHeals() throws Exception {
        RunStore store = mock(RunStore.class);
        AtomicBoolean failing = new AtomicBoolean(true);
        List<UsageRecordDraft> inserted = Collections.synchronizedList(new ArrayList<>());
        doAnswer(inv -> {
            if (failing.get()) {
                throw new IllegalStateException("db down");
            }
            inserted.addAll(inv.getArgument(0));
            return null;
        }).when(store).insertUsageRecords(anyList());
        try (UsageRecorder recorder = new UsageRecorder(store, true, 30, 10, 2, 1)) {
            // 队列容量 2：5 条 offer 必有丢弃；首轮刷盘失败也计 dropped
            for (int i = 0; i < 5; i++) {
                recorder.offer(draft("u1", "internal"));
            }
            await(() -> recorder.stats().flushFailures() >= 1, 2_000);
            UsageRecorder.Stats degraded = recorder.stats();
            assertTrue(degraded.droppedTotal() >= 3, "队列满丢弃 + 批失败：" + degraded);
            assertFalse(degraded.healthy());
            assertTrue(recorder.stats().lastFailureEpochMs() > 0);
            // 恢复：后续批次成功写入，窗口过后健康自愈
            failing.set(false);
            recorder.offer(draft("u1", "memory_capture"));
            await(() -> recorder.stats().flushedRecords() >= 1, 2_000);
            await(recorder::healthy, 2_500);
            UsageRecorder.Stats healed = recorder.stats();
            assertTrue(healed.healthy());
            assertEquals(1, healed.flushedRecords());
            assertTrue(inserted.stream().anyMatch(d -> "memory_capture".equals(d.source())));
        }
    }

    @Test
    void healthyWindowExpiresWithoutWaitingRealTime() throws Exception {
        RunStore store = mock(RunStore.class);
        doAnswer(inv -> {
            throw new IllegalStateException("down");
        }).when(store).insertUsageRecords(anyList());
        try (UsageRecorder recorder = new UsageRecorder(store, true, 50, 1, 1, 60)) {
            recorder.offer(draft("u1", "internal"));
            long base = System.currentTimeMillis();
            await(() -> recorder.stats().droppedTotal() >= 1, 2_000);
            assertTrue(recorder.stats().droppedTotal() >= 1);
            // 窗口内 degraded；窗口外（模拟时间推进）且队列已空 → 自愈
            assertFalse(recorder.healthy(recorder.stats().lastDropEpochMs() + 100));
            assertTrue(recorder.healthy(base + 61_000));
        }
    }

    @Test
    void closeDrainsRemainingQueue() {
        MemoryRunStore store = new MemoryRunStore();
        UsageRecorder recorder = new UsageRecorder(store, true, 60_000, 2, 100, 60);
        for (int i = 0; i < 3; i++) {
            recorder.offer(draft("u1", "memory_capture"));
        }
        recorder.close();
        assertEquals(3, store.listUsageByUser("u1", 10).size());
    }

    @Test
    void observerRoutesRunAttributionToLedgerAndNonRunToRecorder() throws Exception {
        List<UsageRecordDraft> inserted = Collections.synchronizedList(new ArrayList<>());
        RunStore store = mock(RunStore.class);
        doAnswer(inv -> {
            inserted.addAll(inv.getArgument(0));
            return null;
        }).when(store).insertUsageRecords(anyList());
        List<UsageRecordDraft> ledger = new ArrayList<>();
        try (UsageRecorder recorder = new UsageRecorder(store, true, 20, 10, 100, 60)) {
            LlmCallObserver observer = recorder.observer();
            UsageContext.Attribution runAttr = new UsageContext.Attribution(
                    "run-1", "u1", "chat", "chat:t1", "run", 2, ledger::add);
            UsageContext.run(runAttr, () -> observer.onCallEnd(new LlmCallEnd(
                    "m", "main", 10, 5, 12, true, 0, null)));
            assertEquals(1, ledger.size());
            assertEquals("run", ledger.get(0).source());
            assertEquals("run-1", ledger.get(0).runId());
            assertEquals(2, ledger.get(0).attempt());
            assertEquals(10, ledger.get(0).promptTokens());
            assertTrue(inserted.isEmpty(), "run 归属不得进入非 run 批刷队列");

            UsageContext.run(new UsageContext.Attribution(
                    null, "u2", "chat", "chat:t2", "memory_capture", 0, null), () ->
                    observer.onCallEnd(new LlmCallEnd("m", "fast", 3, 4, 8, true, 0, null)));
            UsageContext.clear();
            observer.onCallEnd(new LlmCallEnd("m", "main", 1, 1, 2, false, 0, "error"));
            await(() -> inserted.size() == 2, 2_000);
            UsageRecordDraft mem = inserted.stream()
                    .filter(d -> "memory_capture".equals(d.source())).findFirst().orElseThrow();
            assertEquals("u2", mem.userId());
            assertNull(mem.runId());
            assertEquals("fast", mem.profile());
            UsageRecordDraft internal = inserted.stream()
                    .filter(d -> "internal".equals(d.source())).findFirst().orElseThrow();
            assertNull(internal.userId());
            assertFalse(internal.ok());
            assertEquals("error", internal.errorKind());
        }
    }
}
