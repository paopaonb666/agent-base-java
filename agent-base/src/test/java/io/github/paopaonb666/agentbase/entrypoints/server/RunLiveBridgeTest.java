package io.github.paopaonb666.agentbase.entrypoints.server;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.run.MemoryRunStore;
import io.github.paopaonb666.agentbase.core.run.NewRunRequest;
import io.github.paopaonb666.agentbase.core.run.RunEventDraft;
import io.github.paopaonb666.agentbase.core.run.RunKind;
import io.github.paopaonb666.agentbase.core.run.RunRecord;
import io.github.paopaonb666.agentbase.core.run.RunService;
import io.github.paopaonb666.agentbase.core.run.RunStatus;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import io.github.paopaonb666.agentbase.extensions.redissvc.RedisService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W4 RunLiveBridge：Redis Stream 桥接、off/失败降级提交视图、DB 终态兜底。 */
class RunLiveBridgeTest {

    private Settings settings;
    private MemoryRunStore store;
    private RunService service;

    @BeforeEach
    void setUp() {
        settings = Settings.load(Map.of("ENV", "development"), null);
        store = new MemoryRunStore();
        service = new RunService(store, settings);
    }

    private RunRecord createClaimedRun(String threadId) {
        RunRecord run = service.createRun(new NewRunRequest(null, "u1", "chat", "chat",
                "chat:" + threadId, RunKind.INVOKE, "chat", "main", null));
        return service.claim(run.runId(), "worker-1").run();
    }

    private static RedisService proxy(java.util.function.BiFunction<String, Object[], Object> handler) {
        return (RedisService) Proxy.newProxyInstance(RedisService.class.getClassLoader(),
                new Class<?>[]{RedisService.class}, (p, method, args) -> {
                    if (method.getName().equals("close")) {
                        return null;
                    }
                    return handler.apply(method.getName(), args == null ? new Object[0] : args);
                });
    }

    @Test
    void effectiveModeHonoursConfigAndRedisPresence() {
        RunEventStream stream = new RunEventStream(store, settings.run);
        RunLiveBridge off = new RunLiveBridge(settings.run, null, store, stream);
        assertEquals("off", off.effectiveMode());
        settings.run.liveStream = "off";
        RunLiveBridge configuredOff = new RunLiveBridge(settings.run,
                proxy((m, a) -> null), store, stream);
        assertEquals("off", configuredOff.effectiveMode());
        settings.run.liveStream = "redis-stream";
        RunLiveBridge on = new RunLiveBridge(settings.run, proxy((m, a) -> null), store, stream);
        assertEquals("redis-stream", on.effectiveMode());
        assertEquals("run:abc:live", RunLiveBridge.streamKey("abc"));
    }

    @Test
    void liveTapWritesRedisStreamAndSwallowsFailures() {
        settings.run.liveStream = "redis-stream";
        List<Object[]> xadds = Collections.synchronizedList(new ArrayList<>());
        RedisService redis = proxy((method, args) -> {
            if (method.equals("xadd")) {
                xadds.add(args);
                return "1-0";
            }
            throw new UnsupportedOperationException(method);
        });
        RunLiveBridge bridge = new RunLiveBridge(settings.run, redis, store,
                new RunEventStream(store, settings.run));
        var tap = bridge.liveTap("run-1");
        tap.accept(new Events.DeltaEvent("hi"));
        assertEquals(1, xadds.size());
        assertEquals("run:run-1:live", xadds.get(0)[0]);
        @SuppressWarnings("unchecked")
        Map<String, String> fields = (Map<String, String>) xadds.get(0)[1];
        assertEquals("delta", fields.get("type"));
        assertTrue(fields.get("data").contains("hi"));
        assertEquals(RunLiveBridge.STREAM_MAXLEN, xadds.get(0)[2]);
        assertEquals(RunLiveBridge.STREAM_EXPIRE_SECONDS, xadds.get(0)[3]);

        // XADD 抛错 → 静默（at-most-once，不打断节点）
        RunLiveBridge broken = new RunLiveBridge(settings.run, proxy((m, a) -> {
            throw new IllegalStateException("redis down");
        }), store, new RunEventStream(store, settings.run));
        broken.liveTap("run-1").accept(new Events.DeltaEvent("x"));

        // off 模式不写 Redis
        settings.run.liveStream = "off";
        AtomicInteger calls = new AtomicInteger();
        RunLiveBridge off = new RunLiveBridge(settings.run, proxy((m, a) -> {
            calls.incrementAndGet();
            return null;
        }), store, new RunEventStream(store, settings.run));
        off.liveTap("run-1").accept(new Events.DeltaEvent("x"));
        assertEquals(0, calls.get());
    }

    @Test
    void bridgePumpForwardsStreamEntriesAndStopsAtDone() throws Exception {
        settings.run.liveStream = "redis-stream";
        Map<String, String> runFields = new LinkedHashMap<>();
        runFields.put("type", "run");
        runFields.put("data", Events.dataJson(new Events.RunEvent("r1", 1, "t")));
        Map<String, String> deltaFields = new LinkedHashMap<>();
        deltaFields.put("type", "delta");
        deltaFields.put("data", Events.dataJson(new Events.DeltaEvent("你好")));
        Map<String, String> doneFields = new LinkedHashMap<>();
        doneFields.put("type", "done");
        doneFields.put("data", Events.dataJson(new Events.DoneEvent("chat:t", Events.RunTermination.DONE, "r1")));
        List<RedisService.StreamEntry> entries = List.of(
                new RedisService.StreamEntry("1-0", runFields),
                new RedisService.StreamEntry("2-0", deltaFields),
                new RedisService.StreamEntry("3-0", doneFields));
        RedisService redis = proxy((method, args) -> {
            if (method.equals("xread")) {
                String afterId = (String) args[1];
                int start = 0;
                for (int i = 0; i < entries.size(); i++) {
                    if (entries.get(i).id().equals(afterId)) {
                        start = i + 1;
                    }
                }
                if ("0-0".equals(afterId)) {
                    start = 0;
                }
                int count = (Integer) args[2];
                return entries.subList(Math.min(start, entries.size()),
                        Math.min(start + count, entries.size()));
            }
            throw new UnsupportedOperationException(method);
        });
        RunLiveBridge bridge = new RunLiveBridge(settings.run, redis, store,
                new RunEventStream(store, settings.run));
        List<RunEventStream.Frame> frames = new ArrayList<>();
        bridge.bridgePump("r1", frames::add, new AtomicBoolean(false));
        assertEquals(List.of("run", "delta", "done"),
                frames.stream().map(RunEventStream.Frame::event).toList());
        assertTrue(frames.stream().allMatch(f -> f.id() == null), "live 帧无 id");
        assertTrue(frames.get(1).data().contains("你好"));
    }

    @Test
    void bridgePumpFallsBackToDbTerminalWhenPublishLost() throws Exception {
        RunRecord run = createClaimedRun("live-fallback");
        store.inTransaction(tx -> {
            tx.appendEvents(run.runId(), run.leaseOwner(), run.leaseEpoch(), run.attempt(),
                    List.of(new RunEventDraft("run", Events.dataJson(
                                    new Events.RunEvent(run.runId(), 1, "t"))),
                            new RunEventDraft("done", Events.dataJson(new Events.DoneEvent(
                                    run.threadId(), Events.RunTermination.DONE, run.runId())))));
            RunRecord r = tx.lockRun(run.runId());
            tx.updateRun(RunRecord.builder(r).status(RunStatus.SUCCEEDED).endedAt(tx.now()).build());
            return null;
        });
        RedisService redis = proxy((method, args) -> {
            if (method.equals("xread")) {
                return List.of();
            }
            throw new UnsupportedOperationException(method);
        });
        RunLiveBridge bridge = new RunLiveBridge(settings.run, redis, store,
                new RunEventStream(store, settings.run));
        List<RunEventStream.Frame> frames = new ArrayList<>();
        long started = System.nanoTime();
        bridge.bridgePump(run.runId(), frames::add, new AtomicBoolean(false));
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        assertTrue(elapsedMs < 3_000, "DB 终态兜底应在 1s 巡检内关闭，实际 " + elapsedMs + "ms");
        assertEquals(1, frames.size());
        assertEquals("done", frames.get(0).event());
        assertTrue(frames.get(0).data().contains(run.runId()));
    }

    @Test
    void bridgePumpHonoursCancellationAndOpenOffUsesCommittedView() throws Exception {
        settings.run.liveStream = "redis-stream";
        RunLiveBridge bridge = new RunLiveBridge(settings.run, proxy((m, a) -> {
            if (m.equals("xread")) {
                return List.of();
            }
            throw new UnsupportedOperationException(m);
        }), store, new RunEventStream(store, settings.run));
        List<RunEventStream.Frame> frames = new ArrayList<>();
        bridge.bridgePump("r-none", frames::add, new AtomicBoolean(true));
        assertTrue(frames.isEmpty());

        settings.run.liveStream = "off";
        RunRecord run = createClaimedRun("off-view");
        store.inTransaction(tx -> {
            tx.appendEvents(run.runId(), run.leaseOwner(), run.leaseEpoch(), run.attempt(),
                    List.of(new RunEventDraft("done", Events.dataJson(new Events.DoneEvent(
                            run.threadId(), Events.RunTermination.DONE, run.runId())))));
            RunRecord r = tx.lockRun(run.runId());
            tx.updateRun(RunRecord.builder(r).status(RunStatus.SUCCEEDED).endedAt(tx.now()).build());
            return null;
        });
        RunRecord terminal = store.findRun(run.runId()).orElseThrow();
        RunLiveBridge offBridge = new RunLiveBridge(settings.run, null, store,
                new RunEventStream(store, settings.run));
        SseEmitter emitter = offBridge.open(terminal, 0L, new SseEmitter(0L), null);
        assertNotNull(emitter);
        Thread.sleep(150);
    }

    private void appendAndFinish(RunRecord run, boolean withDone) {
        store.inTransaction(tx -> {
            List<RunEventDraft> drafts = new ArrayList<>();
            drafts.add(new RunEventDraft("run", Events.dataJson(
                    new Events.RunEvent(run.runId(), 1, "t"))));
            if (withDone) {
                drafts.add(new RunEventDraft("done", Events.dataJson(new Events.DoneEvent(
                        run.threadId(), Events.RunTermination.DONE, run.runId()))));
            } else {
                drafts.add(new RunEventDraft("step", Events.dataJson(
                        new Events.StepEvent("chat", "completed", null))));
            }
            tx.appendEvents(run.runId(), run.leaseOwner(), run.leaseEpoch(), run.attempt(), drafts);
            RunRecord r = tx.lockRun(run.runId());
            tx.updateRun(RunRecord.builder(r).status(RunStatus.SUCCEEDED).endedAt(tx.now()).build());
            return null;
        });
    }

    @Test
    void openLiveStreamsDoneFrameAndReleasesSubscriberCallback() throws Exception {
        settings.run.liveStream = "redis-stream";
        Map<String, String> doneFields = new LinkedHashMap<>();
        doneFields.put("type", "done");
        doneFields.put("data", Events.dataJson(new Events.DoneEvent(
                "chat:t", Events.RunTermination.DONE, "r-open")));
        List<RedisService.StreamEntry> entries = List.of(
                new RedisService.StreamEntry("1-0", doneFields));
        RedisService redis = proxy((method, args) -> {
            if (method.equals("xread")) {
                return entries;
            }
            throw new UnsupportedOperationException(method);
        });
        RunRecord run = createClaimedRun("live-open");
        RunLiveBridge bridge = new RunLiveBridge(settings.run, redis, store,
                new RunEventStream(store, settings.run));
        RunEventStream.resetSubscribers();
        assertTrue(RunEventStream.acquireSubscriber("live-u", 1));
        SseEmitter emitter = new SseEmitter(0L);
        bridge.open(run, 0L, emitter, "live-u");
        Thread.sleep(250);
        assertTrue(RunEventStream.acquireSubscriber("live-u", 1), "桥接结束应释放订阅配额");

        // userId=null 的 release 分支
        RunLiveBridge bridgeNullUser = new RunLiveBridge(settings.run, redis, store,
                new RunEventStream(store, settings.run));
        bridgeNullUser.open(run, 0L, new SseEmitter(0L), null);
        Thread.sleep(150);
    }

    @Test
    void openLiveFallsBackToCommittedViewWhenRedisFails() throws Exception {
        settings.run.liveStream = "redis-stream";
        RunRecord run = createClaimedRun("live-fb");
        appendAndFinish(run, true);
        RunRecord terminal = store.findRun(run.runId()).orElseThrow();
        RedisService broken = proxy((method, args) -> {
            throw new IllegalStateException("redis down");
        });
        RunEventStream committed = new RunEventStream(store, 20L, 10_000L, 10);
        RunLiveBridge bridge = new RunLiveBridge(settings.run, broken, store, committed);
        bridge.open(terminal, 0L, new SseEmitter(0L), null);
        Thread.sleep(250);
    }

    @Test
    void openLiveCompleteWithErrorWhenCommittedFallbackAlsoFails() throws Exception {
        settings.run.liveStream = "redis-stream";
        RunRecord run = createClaimedRun("live-fb2");
        RedisService broken = proxy((method, args) -> {
            throw new IllegalStateException("redis down");
        });
        RunEventStream throwing = org.mockito.Mockito.mock(RunEventStream.class);
        org.mockito.Mockito.when(throwing.open(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenThrow(new IllegalStateException("fallback boom"));
        RunLiveBridge bridge = new RunLiveBridge(settings.run, broken, store, throwing);
        bridge.open(run, 0L, new SseEmitter(0L), "u1");
        Thread.sleep(200);
    }

    @Test
    void bridgePumpSkipsMalformedEntriesAndHandlesTerminalWithoutTerminalEvent() throws Exception {
        settings.run.liveStream = "redis-stream";
        Map<String, String> missingData = new LinkedHashMap<>();
        missingData.put("type", "delta");
        Map<String, String> deltaFields = new LinkedHashMap<>();
        deltaFields.put("type", "delta");
        deltaFields.put("data", Events.dataJson(new Events.DeltaEvent("ok")));
        Map<String, String> doneFields = new LinkedHashMap<>();
        doneFields.put("type", "done");
        doneFields.put("data", Events.dataJson(new Events.DoneEvent(
                "chat:t", Events.RunTermination.DONE, "r-mal")));
        List<RedisService.StreamEntry> entries = List.of(
                new RedisService.StreamEntry("1-0", missingData),
                new RedisService.StreamEntry("2-0", deltaFields),
                new RedisService.StreamEntry("3-0", doneFields));
        RedisService redis = proxy((method, args) -> {
            if (method.equals("xread")) {
                return entries;
            }
            throw new UnsupportedOperationException(method);
        });
        RunLiveBridge bridge = new RunLiveBridge(settings.run, redis, store,
                new RunEventStream(store, settings.run));
        List<RunEventStream.Frame> frames = new ArrayList<>();
        bridge.bridgePump("r-mal", frames::add, new AtomicBoolean(false));
        assertEquals(2, frames.size());
        assertEquals("delta", frames.get(0).event());
        assertEquals("done", frames.get(1).event());

        // 终态但最近事件没有 done/error：DB 兜底直接结束（不补发）
        RunRecord run = createClaimedRun("live-nodone");
        appendAndFinish(run, false);
        RedisService empty = proxy((method, args) -> {
            if (method.equals("xread")) {
                return List.of();
            }
            throw new UnsupportedOperationException(method);
        });
        RunLiveBridge bridge2 = new RunLiveBridge(settings.run, empty, store,
                new RunEventStream(store, settings.run));
        List<RunEventStream.Frame> none = new ArrayList<>();
        long started = System.nanoTime();
        bridge2.bridgePump(run.runId(), none::add, new AtomicBoolean(false));
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        assertTrue(elapsedMs < 3_000, "终态兜底应在 1s 巡检内退出，实际 " + elapsedMs + "ms");
        assertTrue(none.isEmpty());

        // 查不到 run 时继续轮询直到取消
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicInteger calls = new AtomicInteger();
        RedisService missingRedis = proxy((method, args) -> {
            if (method.equals("xread")) {
                if (calls.incrementAndGet() >= 60) {
                    cancelled.set(true);
                }
                return List.of();
            }
            throw new UnsupportedOperationException(method);
        });
        RunLiveBridge bridge3 = new RunLiveBridge(settings.run, missingRedis, store,
                new RunEventStream(store, settings.run));
        bridge3.bridgePump("missing-run", f -> { }, cancelled);
    }
}
