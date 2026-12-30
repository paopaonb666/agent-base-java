package io.github.paopaonb666.agentbase.entrypoints.server;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.EventSink;
import io.github.paopaonb666.agentbase.core.run.RunRecord;
import io.github.paopaonb666.agentbase.core.run.RunStore;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import io.github.paopaonb666.agentbase.extensions.redissvc.RedisService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * queue 模式 attached 实时流桥（W4 v3 §3.2）：worker live tap 写 Redis Stream
 * {@code run:{id}:live}（MAXLEN ~4096 / EXPIRE 3600）；app 从 {@code 0-0} XREAD
 * 晚订阅也能拿到早先 token。Redis 不可用或 {@code RUN_LIVE_STREAM=off} 时
 * 诚实降级为提交视图（{@link RunEventStream} 节点级回放）。
 */
public final class RunLiveBridge {

    private static final Logger LOG = LoggerFactory.getLogger(RunLiveBridge.class);
    public static final int STREAM_MAXLEN = 4096;
    public static final long STREAM_EXPIRE_SECONDS = 3600L;

    private final Settings.RunSettings settings;
    private final RedisService redis;
    private final RunStore store;
    private final RunEventStream eventStream;

    public RunLiveBridge(Settings.RunSettings settings, RedisService redis, RunStore store,
                         RunEventStream eventStream) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.redis = redis;
        this.store = store;
        this.eventStream = eventStream;
    }

    public static String streamKey(String runId) {
        return "run:" + runId + ":live";
    }

    /** 实际生效模式：redis-stream（Redis 可用且配置允许）或 off（降级提交视图）。 */
    public String effectiveMode() {
        return redis != null && "redis-stream".equals(settings.liveStream) ? "redis-stream" : "off";
    }

    /** worker 侧 live tap：逐条 XADD 到 run:{id}:live；off/失败静默丢弃（at-most-once）。 */
    public EventSink liveTap(String runId) {
        if (!"redis-stream".equals(effectiveMode())) {
            return event -> { };
        }
        String key = streamKey(runId);
        return event -> {
            try {
                Map<String, String> fields = new LinkedHashMap<>();
                fields.put("type", Events.typeOf(event));
                fields.put("data", Events.dataJson(event));
                redis.xadd(key, fields, STREAM_MAXLEN, STREAM_EXPIRE_SECONDS);
            } catch (RuntimeException e) {
                LOG.debug("run-live-bridge: XADD 失败（降级由提交视图兜底）run={}：{}", runId, e.toString());
            }
        };
    }

    /** attached 流入口：redis-stream 桥接实时流；off/Redis 不可用走提交视图。 */
    public SseEmitter open(RunRecord run, long afterSeq, SseEmitter emitter, String userId) {
        return open(run, afterSeq, emitter, userId, null);
    }

    /** 带订阅租约的 attached 流入口（v3 §7.2）：桥接失败降级提交视图时租约随流转移。 */
    public SseEmitter open(RunRecord run, long afterSeq, SseEmitter emitter, String userId,
                           RunEventStream.SubscriberLease lease) {
        if (!"redis-stream".equals(effectiveMode())) {
            return lease != null
                    ? eventStream.open(run, afterSeq, emitter, userId, lease)
                    : eventStream.open(run, afterSeq, emitter, userId);
        }
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicBoolean leaseTransferred = new AtomicBoolean(false);
        Runnable release = () -> {
            if (cancelled.compareAndSet(false, true)) {
                if (lease != null) {
                    lease.release();
                } else if (userId != null) {
                    RunEventStream.releaseSubscriber(userId);
                }
            }
        };
        emitter.onCompletion(release);
        emitter.onTimeout(release);
        emitter.onError(t -> release.run());
        Thread thread = new Thread(() -> {
            try {
                bridgeLoop(run.runId(), emitter, cancelled);
                emitter.complete();
            } catch (Exception e) {
                if (!cancelled.get()) {
                    LOG.debug("run-live-bridge: 实时流桥结束（降级提交视图）run={}：{}",
                            run.runId(), e.toString());
                    try {
                        if (lease != null) {
                            eventStream.open(run, afterSeq, emitter, userId, lease);
                            leaseTransferred.set(true);
                        } else {
                            eventStream.open(run, afterSeq, emitter, null);
                        }
                    } catch (RuntimeException ignored) {
                        try {
                            emitter.completeWithError(e);
                        } catch (RuntimeException ignored2) {
                            // emitter 已关闭
                        }
                    }
                }
            } finally {
                if (!leaseTransferred.get()) {
                    release.run();
                }
            }
        }, "run-live-" + run.runId());
        thread.setDaemon(true);
        thread.start();
        return emitter;
    }

    private void bridgeLoop(String runId, SseEmitter emitter, AtomicBoolean cancelled) throws Exception {
        bridgePump(runId, frame -> emitter.send(SseEmitter.event()
                .name(frame.event()).data(frame.data())), cancelled);
    }

    /** 可测桥接泵体：XREAD 从 0-0 起读 → 逐条转发；done/error 或 DB 终态兜底结束。 */
    public void bridgePump(String runId, RunEventStream.FrameSink sink, AtomicBoolean cancelled)
            throws Exception {
        String key = streamKey(runId);
        String lastId = "0-0";
        long lastProbe = System.currentTimeMillis();
        while (!cancelled.get() && !Thread.currentThread().isInterrupted()) {
            List<RedisService.StreamEntry> entries = redis.xread(key, lastId, 100, 200L);
            for (RedisService.StreamEntry entry : entries) {
                lastId = entry.id();
                String type = entry.fields().get("type");
                String data = entry.fields().get("data");
                if (type == null || data == null) {
                    continue;
                }
                sink.send(new RunEventStream.Frame(null, type, data));
                if ("done".equals(type) || "error".equals(type)) {
                    return;
                }
            }
            long now = System.currentTimeMillis();
            if (now - lastProbe >= 1000L) {
                lastProbe = now;
                RunRecord current = store.findRun(runId).orElse(null);
                if (current != null && current.status().isTerminal()) {
                    List<io.github.paopaonb666.agentbase.core.run.RunEventRecord> tail =
                            store.listEvents(runId, Math.max(0, current.lastSeq() - 2), 2);
                    for (var ev : tail) {
                        if ("done".equals(ev.eventType()) || "error".equals(ev.eventType())) {
                            sink.send(new RunEventStream.Frame(null, ev.eventType(), ev.eventJson()));
                            return;
                        }
                    }
                    return;
                }
            }
            if (entries.isEmpty()) {
                Thread.sleep(20L);
            }
        }
    }
}
