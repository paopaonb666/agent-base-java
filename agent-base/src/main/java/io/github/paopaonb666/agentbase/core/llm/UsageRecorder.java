package io.github.paopaonb666.agentbase.core.llm;

import io.github.paopaonb666.agentbase.core.run.RunStore;
import io.github.paopaonb666.agentbase.core.run.UsageRecordDraft;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 非 run 来源（memory_capture / compaction / internal）的计量批刷器
 * （W5 v2 §7.3）：有界队列 + 单守护线程，按 {@code USAGE_FLUSH_INTERVAL_MS}
 * 定时或满批触发刷盘；{@code offer} 永不向模型调用线程抛异常；健康判定
 * 只看滑动窗口（丢弃 / 刷盘停滞），波动过去自动恢复；累计计数进观测。
 */
public final class UsageRecorder implements AutoCloseable {

    public record Stats(long queued, long droppedTotal, long flushFailures, long flushedRecords,
                        long lastFlushMillis, long lastSuccessEpochMs, long lastDropEpochMs,
                        long lastFailureEpochMs, boolean healthy) {
    }

    private final RunStore store;
    private final boolean enabled;
    private final int flushIntervalMs;
    private final int batchSize;
    private final int windowMs;
    private final ArrayBlockingQueue<UsageRecordDraft> queue;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();
    private final AtomicLong flushed = new AtomicLong();
    private final AtomicLong lastFlushMillis = new AtomicLong();
    private final AtomicLong lastSuccessAt = new AtomicLong();
    private final AtomicLong lastDropAt = new AtomicLong();
    private final AtomicLong lastFailureAt = new AtomicLong();
    private final long startedAt = System.currentTimeMillis();
    private final Thread flusher;
    private final CountDownLatch stopped = new CountDownLatch(1);

    public UsageRecorder(RunStore store, int flushIntervalMs, int batchSize, int capacity,
                         int windowSeconds) {
        this.store = store;
        this.enabled = true;
        this.flushIntervalMs = Math.max(10, flushIntervalMs);
        this.batchSize = Math.max(1, batchSize);
        this.windowMs = Math.max(1, windowSeconds) * 1000;
        this.queue = new ArrayBlockingQueue<>(Math.max(1, capacity));
        this.flusher = new Thread(this::loop, "usage-recorder");
        this.flusher.setDaemon(true);
        this.flusher.start();
    }

    public UsageRecorder(RunStore store, boolean enabled, int flushIntervalMs, int batchSize,
                         int capacity, int windowSeconds) {
        this.store = store;
        this.enabled = enabled;
        this.flushIntervalMs = Math.max(10, flushIntervalMs);
        this.batchSize = Math.max(1, batchSize);
        this.windowMs = Math.max(1, windowSeconds) * 1000;
        this.queue = new ArrayBlockingQueue<>(Math.max(1, capacity));
        if (!enabled) {
            this.stopped.countDown();
            this.flusher = null;
            return;
        }
        this.flusher = new Thread(this::loop, "usage-recorder");
        this.flusher.setDaemon(true);
        this.flusher.start();
    }

    /** 非 run 记录入队；队列满记 dropped 后丢弃（永不抛给调用方）。 */
    public void offer(UsageRecordDraft draft) {
        if (draft == null || !enabled) {
            return;
        }
        if (!queue.offer(draft)) {
            dropped.incrementAndGet();
            lastDropAt.set(System.currentTimeMillis());
        }
    }

    /** 生成 observer：run 归属写 ledger，非 run 归属入队批刷。 */
    public LlmCallObserver observer() {
        return end -> {
            try {
                UsageContext.Attribution a = UsageContext.current();
                String source = a == null || a.source() == null || a.source().isBlank()
                        ? "internal" : a.source();
                UsageRecordDraft draft = new UsageRecordDraft(
                        a == null ? null : a.runId(),
                        a == null ? null : a.userId(),
                        a == null ? null : a.module(),
                        a == null ? null : a.threadId(),
                        source, end.profile(), end.model(),
                        end.promptTokens(), end.completionTokens(),
                        end.promptTokens() + end.completionTokens(),
                        (int) Math.min(Integer.MAX_VALUE, end.durationMs()),
                        end.ok(), end.fallbackIndex(), end.errorKind(),
                        a == null ? 0 : a.attempt());
                if (a != null && a.runSink() != null) {
                    a.runSink().accept(draft);
                } else {
                    offer(draft);
                }
            } catch (RuntimeException ignored) {
                // 计量只记不拦：观测失败不得打断模型调用线程。
            }
        };
    }

    private void loop() {
        try {
            long nextFlush = System.currentTimeMillis() + flushIntervalMs;
            while (running.get()) {
                long now = System.currentTimeMillis();
                if (queue.size() >= batchSize || now >= nextFlush) {
                    flushOnce();
                    nextFlush = System.currentTimeMillis() + flushIntervalMs;
                }
                long waitMs = Math.max(1L, Math.min(50L, nextFlush - System.currentTimeMillis()));
                try {
                    Thread.sleep(waitMs);
                } catch (InterruptedException e) {
                    if (!running.get()) {
                        break;
                    }
                }
            }
        } finally {
            stopped.countDown();
        }
    }

    /** 刷一批（≤ batchSize）；返回实际刷入条数。失败记 dropped/failures 后丢弃该批。 */
    public int flushOnce() {
        if (!enabled || queue.isEmpty()) {
            return 0;
        }
        List<UsageRecordDraft> batch = new ArrayList<>(Math.min(batchSize, queue.size()));
        queue.drainTo(batch, batchSize);
        if (batch.isEmpty()) {
            return 0;
        }
        long start = System.nanoTime();
        try {
            if (store == null) {
                throw new IllegalStateException("usage store unavailable");
            }
            store.insertUsageRecords(batch);
            long now = System.currentTimeMillis();
            flushed.addAndGet(batch.size());
            lastSuccessAt.set(now);
            lastFlushMillis.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
            return batch.size();
        } catch (RuntimeException e) {
            long now = System.currentTimeMillis();
            failures.incrementAndGet();
            dropped.addAndGet(batch.size());
            lastDropAt.set(now);
            lastFailureAt.set(now);
            return 0;
        }
    }

    /** 窗口化健康：窗口内丢弃/失败，或队列非空且最近成功刷盘超过 3×interval（含从未成功）→ 不健康。 */
    public boolean healthy(long nowMs) {
        if (!enabled) {
            return true;
        }
        long drop = lastDropAt.get();
        if (drop > 0 && nowMs - drop <= windowMs) {
            return false;
        }
        if (!queue.isEmpty()) {
            long last = lastSuccessAt.get() > 0 ? lastSuccessAt.get() : startedAt;
            if (nowMs - last > 3L * flushIntervalMs) {
                return false;
            }
        }
        return true;
    }

    public boolean healthy() {
        return healthy(System.currentTimeMillis());
    }

    public Stats stats() {
        long now = System.currentTimeMillis();
        return new Stats(queue.size(), dropped.get(), failures.get(), flushed.get(),
                lastFlushMillis.get(), lastSuccessAt.get(), lastDropAt.get(),
                lastFailureAt.get(), healthy(now));
    }

    public boolean enabled() {
        return enabled;
    }

    /** Prometheus 文本（累计值只进 /metrics；/health 用窗口化 healthy）。 */
    public String renderMetrics() {
        Stats s = stats();
        return "usage_records_dropped_total " + s.droppedTotal() + "\n"
                + "usage_flush_failures_total " + s.flushFailures() + "\n"
                + "usage_records_flushed_total " + s.flushedRecords() + "\n"
                + "usage_queue_depth " + s.queued() + "\n"
                + "usage_flush_seconds " + (s.lastFlushMillis() / 1000.0) + "\n"
                + "usage_healthy " + (s.healthy() ? 1 : 0) + "\n";
    }

    @Override
    public void close() {
        if (!enabled) {
            return;
        }
        running.set(false);
        if (flusher != null) {
            flusher.interrupt();
            try {
                stopped.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!queue.isEmpty() && System.nanoTime() < deadline) {
            if (flushOnce() == 0 && !queue.isEmpty()) {
                break;
            }
        }
    }
}
