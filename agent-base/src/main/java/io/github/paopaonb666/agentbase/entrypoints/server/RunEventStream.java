package io.github.paopaonb666.agentbase.entrypoints.server;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.run.RunEventRecord;
import io.github.paopaonb666.agentbase.core.run.RunRecord;
import io.github.paopaonb666.agentbase.extensions.redissvc.RedisService;
import io.github.paopaonb666.agentbase.core.run.RunStatus;
import io.github.paopaonb666.agentbase.core.run.RunStore;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.UUID;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 提交视图 SSE 流（W4 v3 §4.1）：分页回放 (after_seq, highWatermark] → 统一
 * 循环：静默巡检（默认 2s）拉 DB 补齐 → 终态且 lastSent >= last_seq 关闭；
 * 每 15s ping（无 id）；持久事件帧带 {@code id: seq}。
 */
public final class RunEventStream {

    private static final Logger LOG = LoggerFactory.getLogger(RunEventStream.class);
    private static final long PING_INTERVAL_MS = 15_000L;

    public record Frame(String id, String event, String data) {
    }

    @FunctionalInterface
    public interface FrameSink {
        void send(Frame frame) throws Exception;
    }

    /** 每用户并发订阅配额（进程内；Redis ZSET 口径在文档说明）。 */
    private static final ConcurrentHashMap<String, AtomicInteger> SUBSCRIBERS =
            new ConcurrentHashMap<>();

    public static boolean acquireSubscriber(String userId, int maxPerUser) {
        AtomicInteger count = SUBSCRIBERS.computeIfAbsent(userId, k -> new AtomicInteger());
        while (true) {
            int current = count.get();
            if (current >= maxPerUser) {
                return false;
            }
            if (count.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    public static void releaseSubscriber(String userId) {
        AtomicInteger count = SUBSCRIBERS.get(userId);
        if (count != null) {
            count.updateAndGet(v -> Math.max(0, v - 1));
        }
    }

    public static void resetSubscribers() {
        SUBSCRIBERS.clear();
    }

    /**
     * SSE 订阅租约（v3 §7.2）：Redis 可用时按 ZSET {@code sse:sub:{user}}
     * 跨实例限额，Redis 不可用/未启用退化为进程内计数。
     */
    public static final class SubscriberLease {
        private static final long LEASE_MS = 120_000L;
        private final String userId;
        private final String redisKey;
        private final String token;
        private final RedisService redis;
        private final boolean local;
        private final AtomicBoolean released = new AtomicBoolean(false);

        private SubscriberLease(String userId, String redisKey, String token, RedisService redis,
                                boolean local) {
            this.userId = userId;
            this.redisKey = redisKey;
            this.token = token;
            this.redis = redis;
            this.local = local;
        }

        public void refresh() {
            if (released.get() || redis == null) {
                return;
            }
            try {
                redis.sseRefresh(redisKey, token, System.currentTimeMillis() + LEASE_MS, 120L);
            } catch (RuntimeException e) {
                LOG.debug("run-event-stream: SSE 配额续期失败（TTL 兜底过期）：{}", e.toString());
            }
        }

        public void release() {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            if (redis != null) {
                try {
                    redis.sseRelease(redisKey, token);
                    return;
                } catch (RuntimeException e) {
                    LOG.debug("run-event-stream: SSE 配额释放失败（TTL 兜底过期）：{}", e.toString());
                    return;
                }
            }
            if (local && userId != null) {
                releaseSubscriber(userId);
            }
        }
    }

    /**
     * 获取订阅配额：Redis 可用时走 ZSET 原子门（多实例共享），Redis 未启用
     * 或故障时退化为进程内计数（单实例精确）。返回 null 表示超限。
     */
    public static SubscriberLease acquire(String userId, int maxPerUser, RedisService redis) {
        if (maxPerUser <= 0) {
            return new SubscriberLease(userId, null, null, null, false);
        }
        if (redis != null) {
            try {
                String key = "sse:sub:" + userId;
                String token = UUID.randomUUID().toString();
                long now = System.currentTimeMillis();
                if (redis.sseAcquire(key, token, now, now + 120_000L, maxPerUser, 120L)) {
                    return new SubscriberLease(userId, key, token, redis, false);
                }
                return null;
            } catch (RuntimeException e) {
                LOG.warn("run-event-stream: SSE Redis 配额不可用，退化进程内计数：{}", e.toString());
            }
        }
        if (!acquireSubscriber(userId, maxPerUser)) {
            return null;
        }
        return new SubscriberLease(userId, null, null, null, true);
    }

    private final RunStore store;
    private final long idleProbeMs;
    private final long pingIntervalMs;
    private final int replayBatch;

    public RunEventStream(RunStore store, Settings.RunSettings run) {
        this(store, run.sseIdleProbeMs, PING_INTERVAL_MS, run.sseReplayBatch);
    }

    public RunEventStream(RunStore store, long idleProbeMs, long pingIntervalMs, int replayBatch) {
        this.store = Objects.requireNonNull(store, "store");
        this.idleProbeMs = Math.max(10L, idleProbeMs);
        this.pingIntervalMs = Math.max(50L, pingIntervalMs);
        this.replayBatch = Math.max(1, replayBatch);
    }

    public SseEmitter open(RunRecord run, long afterSeq, SseEmitter emitter, String userId) {
        return open(run, afterSeq, emitter, userId, null);
    }

    public SseEmitter open(RunRecord run, long afterSeq, SseEmitter emitter, String userId,
                           SubscriberLease lease) {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        Runnable release = () -> {
            if (cancelled.compareAndSet(false, true)) {
                if (lease != null) {
                    lease.release();
                } else if (userId != null) {
                    releaseSubscriber(userId);
                }
            }
        };
        emitter.onCompletion(release);
        emitter.onTimeout(release);
        emitter.onError(t -> release.run());
        Thread thread = new Thread(() -> {
            try {
                pump(run, afterSeq, frame -> {
                    if (cancelled.get()) {
                        throw new IllegalStateException("cancelled");
                    }
                    SseEmitter.SseEventBuilder builder = SseEmitter.event();
                    if (frame.id() != null) {
                        builder.id(frame.id());
                    }
                    emitter.send(builder.name(frame.event()).data(frame.data()));
                }, cancelled, lease == null ? null : lease::refresh);
                emitter.complete();
            } catch (Exception e) {
                if (!cancelled.get()) {
                    LOG.debug("run-event-stream: 流结束 run={}：{}", run.runId(), e.toString());
                    try {
                        emitter.completeWithError(e);
                    } catch (RuntimeException ignored) {
                        // emitter 已关闭
                    }
                }
            } finally {
                release.run();
            }
        }, "run-events-" + run.runId());
        thread.setDaemon(true);
        thread.start();
        return emitter;
    }

    /** 可测泵体：按提交视图回放并巡检直到终态；ping 不入库且无 id。 */
    public void pump(RunRecord initial, long afterSeq, FrameSink sink, AtomicBoolean cancelled)
            throws Exception {
        pump(initial, afterSeq, sink, cancelled, null);
    }

    public void pump(RunRecord initial, long afterSeq, FrameSink sink, AtomicBoolean cancelled,
                     Runnable onPing)
            throws Exception {
        String runId = initial.runId();
        long lastSent = Math.max(0L, afterSeq);
        long high = initial.lastSeq();
        String lastType = null;
        lastSent = replay(runId, lastSent, high, sink);
        lastType = lastEventType(runId, lastSent, lastType);
        long lastActivity = System.currentTimeMillis();
        while (!cancelled.get() && !Thread.currentThread().isInterrupted()) {
            RunRecord current = store.findRun(runId).orElse(null);
            if (current == null) {
                return;
            }
            long lastSeq = current.lastSeq();
            if (lastSeq > lastSent) {
                lastSent = replay(runId, lastSent, lastSeq, sink);
                lastType = lastEventType(runId, lastSent, lastType);
                lastActivity = System.currentTimeMillis();
            }
            if (current.status().isTerminal() && lastSent >= lastSeq) {
                if (!"done".equals(lastType) && !"error".equals(lastType)) {
                    sendTerminal(current, sink);
                }
                return;
            }
            long now = System.currentTimeMillis();
            if (now - lastActivity >= pingIntervalMs) {
                sink.send(new Frame(null, "ping", Events.dataJson(new Events.PingEvent())));
                if (onPing != null) {
                    onPing.run();
                }
                lastActivity = now;
            }
            Thread.sleep(idleProbeMs);
        }
    }

    private long replay(String runId, long lastSent, long high, FrameSink sink) throws Exception {
        while (lastSent < high) {
            List<RunEventRecord> batch = store.listEvents(runId, lastSent, replayBatch);
            if (batch.isEmpty()) {
                break;
            }
            for (RunEventRecord event : batch) {
                if (event.seq() > high) {
                    break;
                }
                sink.send(new Frame(String.valueOf(event.seq()), event.eventType(), event.eventJson()));
                lastSent = event.seq();
            }
            if (batch.size() < replayBatch) {
                break;
            }
        }
        return lastSent;
    }

    private String lastEventType(String runId, long lastSent, String fallback) {
        if (lastSent <= 0) {
            return fallback;
        }
        List<RunEventRecord> last = store.listEvents(runId, lastSent - 1, 1);
        return last.isEmpty() ? fallback : last.get(0).eventType();
    }

    private void sendTerminal(RunRecord run, FrameSink sink) throws Exception {
        String runId = run.runId();
        if (run.status() == RunStatus.FAILED) {
            sink.send(new Frame(null, "error", Events.dataJson(new Events.ErrorEvent(
                    run.errorMessage() == null ? "run failed" : run.errorMessage(),
                    run.errorCode(), runId))));
            sink.send(new Frame(null, "done", Events.dataJson(new Events.DoneEvent(
                    run.threadId(), Events.RunTermination.FAILED, runId))));
        } else {
            Events.RunTermination termination = run.status() == RunStatus.CANCELLED
                    ? Events.RunTermination.CANCELLED
                    : ("partial".equals(run.outcome())
                    ? Events.RunTermination.PARTIAL : Events.RunTermination.DONE);
            sink.send(new Frame(null, "done", Events.dataJson(new Events.DoneEvent(
                    run.threadId(), termination, runId))));
        }
    }
}
