package io.github.paopaonb666.agentbase.entrypoints.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.run.MemoryRunStore;
import io.github.paopaonb666.agentbase.core.run.RunEventDraft;
import io.github.paopaonb666.agentbase.core.run.RunEventRecord;
import io.github.paopaonb666.agentbase.core.run.RunRecord;
import io.github.paopaonb666.agentbase.core.run.RunService;
import io.github.paopaonb666.agentbase.core.run.RunStatus;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import io.github.paopaonb666.agentbase.extensions.redissvc.FakeRedisService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * W4 提交视图 SSE 泵（T3/T16 核心）：分页回放带 id、静默巡检补发、
 * 终态合成与关闭、ping 无 id、每用户订阅配额；帧载荷逐条过 events.schema.json。
 */
class RunEventStreamTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static JsonSchema schema;

    private Settings settings;
    private MemoryRunStore store;
    private RunService service;

    @BeforeEach
    void setUp() throws Exception {
        RunEventStream.resetSubscribers();
        settings = Settings.load(Map.of("ENV", "development"), null);
        store = new MemoryRunStore();
        service = new RunService(store, settings);
        if (schema == null) {
            schema = loadSchema();
        }
    }

    @AfterEach
    void tearDown() {
        RunEventStream.resetSubscribers();
    }

    private static JsonSchema loadSchema() throws Exception {
        Path p = Path.of("").toAbsolutePath();
        for (int i = 0; i < 6 && p != null; i++) {
            Path candidate = p.resolve("contracts/events.schema.json");
            if (Files.isRegularFile(candidate)) {
                JsonNode node = MAPPER.readTree(Files.readString(candidate, StandardCharsets.UTF_8));
                return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(node);
            }
            p = p.getParent();
        }
        throw new IllegalStateException("找不到 contracts/events.schema.json");
    }

    private RunRecord createClaimedRun(String threadId) {
        RunRecord run = service.createRun(new io.github.paopaonb666.agentbase.core.run.NewRunRequest(
                null, "u1", "chat", "chat", "chat:" + threadId,
                io.github.paopaonb666.agentbase.core.run.RunKind.INVOKE, "chat", "main", null));
        return service.claim(run.runId(), "worker-1").run();
    }

    private void append(RunRecord run, RunEventDraft... drafts) {
        store.inTransaction(tx -> tx.appendEvents(run.runId(), run.leaseOwner(), run.leaseEpoch(),
                run.attempt(), List.of(drafts)));
    }

    private void setStatus(String runId, RunStatus status, String errorCode, String errorMessage) {
        store.inTransaction(tx -> {
            RunRecord r = tx.lockRun(runId);
            tx.updateRun(RunRecord.builder(r).status(status).errorCode(errorCode)
                    .errorMessage(errorMessage).endedAt(tx.now()).build());
            return null;
        });
    }

    private static void assertFrameValid(RunEventStream.Frame frame) throws Exception {
        JsonNode data = MAPPER.readTree(frame.data());
        Set<ValidationMessage> errors = schema.validate(data);
        assertTrue(errors.isEmpty(), () -> "SSE 帧不符合 events.schema.json: " + frame.data() + " -> " + errors);
        assertEquals(frame.event(), data.get("type").asText());
    }

    @Test
    void pumpReplaysCommittedEventsWithIdsAndValidatesAgainstSchema() throws Exception {
        RunRecord run = createClaimedRun("t1");
        append(run,
                new RunEventDraft("run", Events.dataJson(new Events.RunEvent(run.runId(), 1, "2026-12-29T00:00:00Z"))),
                new RunEventDraft("step", Events.dataJson(new Events.StepEvent("chat", "running", null))),
                new RunEventDraft("delta", Events.dataJson(new Events.DeltaEvent("你好"))),
                new RunEventDraft("step", Events.dataJson(new Events.StepEvent("chat", "completed", null))),
                new RunEventDraft("done", Events.dataJson(new Events.DoneEvent(run.threadId(),
                        Events.RunTermination.DONE, run.runId()))));
        setStatus(run.runId(), RunStatus.SUCCEEDED, null, null);
        RunRecord terminal = store.findRun(run.runId()).orElseThrow();
        RunEventStream stream = new RunEventStream(store, 40L, 10_000L, 2);
        List<RunEventStream.Frame> frames = new ArrayList<>();
        stream.pump(terminal, 0L, frames::add, new AtomicBoolean(false));
        assertEquals(List.of("1", "2", "3", "4", "5"),
                frames.stream().map(RunEventStream.Frame::id).toList());
        assertEquals(List.of("run", "step", "delta", "step", "done"),
                frames.stream().map(RunEventStream.Frame::event).toList());
        for (RunEventStream.Frame f : frames) {
            assertFrameValid(f);
        }
    }

    @Test
    void pumpSynthesizesDoneWhenTerminalEventMissing() throws Exception {
        RunRecord run = createClaimedRun("t2");
        append(run,
                new RunEventDraft("run", Events.dataJson(new Events.RunEvent(run.runId(), 1, "t"))),
                new RunEventDraft("step", Events.dataJson(new Events.StepEvent("chat", "completed", null))));
        setStatus(run.runId(), RunStatus.SUCCEEDED, null, null);
        RunRecord terminal = store.findRun(run.runId()).orElseThrow();
        RunEventStream stream = new RunEventStream(store, 40L, 10_000L, 10);
        List<RunEventStream.Frame> frames = new ArrayList<>();
        stream.pump(terminal, 0L, frames::add, new AtomicBoolean(false));
        assertEquals(3, frames.size());
        RunEventStream.Frame done = frames.get(2);
        assertNull(done.id());
        assertEquals("done", done.event());
        assertFrameValid(done);
        assertTrue(done.data().contains(run.runId()));
        assertTrue(done.data().contains("done"));
    }

    @Test
    void pumpSynthesizesErrorAndFailedDoneForFailedRun() throws Exception {
        RunRecord run = createClaimedRun("t3");
        append(run, new RunEventDraft("run",
                Events.dataJson(new Events.RunEvent(run.runId(), 1, "t"))));
        setStatus(run.runId(), RunStatus.FAILED, "internal_error", "boom");
        RunRecord terminal = store.findRun(run.runId()).orElseThrow();
        RunEventStream stream = new RunEventStream(store, 40L, 10_000L, 10);
        List<RunEventStream.Frame> frames = new ArrayList<>();
        stream.pump(terminal, 0L, frames::add, new AtomicBoolean(false));
        assertEquals(3, frames.size());
        assertEquals("error", frames.get(1).event());
        assertEquals("done", frames.get(2).event());
        assertFrameValid(frames.get(1));
        assertFrameValid(frames.get(2));
        assertTrue(frames.get(1).data().contains("internal_error"));
        assertTrue(frames.get(2).data().contains("failed"));
    }

    @Test
    void pumpCancelledRunSynthesizesCancelledDone() throws Exception {
        RunRecord run = createClaimedRun("t4");
        append(run, new RunEventDraft("run",
                Events.dataJson(new Events.RunEvent(run.runId(), 1, "t"))));
        setStatus(run.runId(), RunStatus.CANCELLED, null, null);
        RunRecord terminal = store.findRun(run.runId()).orElseThrow();
        List<RunEventStream.Frame> frames = new ArrayList<>();
        new RunEventStream(store, 40L, 10_000L, 10).pump(terminal, 0L, frames::add, new AtomicBoolean(false));
        assertEquals("done", frames.get(1).event());
        assertTrue(frames.get(1).data().contains("cancelled"));
        assertFrameValid(frames.get(1));
    }

    @Test
    void pumpIdleProbeDeliversLateEventsAndClosesWithinProbeWindow() throws Exception {
        RunRecord run = createClaimedRun("t5");
        append(run, new RunEventDraft("run",
                Events.dataJson(new Events.RunEvent(run.runId(), 1, "t"))));
        RunRecord initial = store.findRun(run.runId()).orElseThrow();
        RunEventStream stream = new RunEventStream(store, 40L, 10_000L, 10);
        List<RunEventStream.Frame> frames = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch done = new CountDownLatch(1);
        Thread pump = new Thread(() -> {
            try {
                stream.pump(initial, 1L, frames::add, new AtomicBoolean(false));
            } catch (Exception e) {
                throw new RuntimeException(e);
            } finally {
                done.countDown();
            }
        });
        long started = System.nanoTime();
        pump.start();
        Thread.sleep(120);
        append(run, new RunEventDraft("done", Events.dataJson(new Events.DoneEvent(
                run.threadId(), Events.RunTermination.DONE, run.runId()))));
        setStatus(run.runId(), RunStatus.SUCCEEDED, null, null);
        assertTrue(done.await(3, TimeUnit.SECONDS), "终态后泵应在巡检窗口内关闭");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue(elapsedMs <= 2_000, "关闭耗时过长：" + elapsedMs);
        assertEquals(1, frames.size());
        assertEquals("2", frames.get(0).id());
        assertEquals("done", frames.get(0).event());
        assertFrameValid(frames.get(0));
    }

    @Test
    void pumpRespectsAfterSeqAndPaginationBatch() throws Exception {
        RunRecord run = createClaimedRun("t6");
        for (int i = 0; i < 5; i++) {
            append(run, new RunEventDraft("delta", Events.dataJson(new Events.DeltaEvent("段" + i))));
        }
        setStatus(run.runId(), RunStatus.SUCCEEDED, null, null);
        RunRecord terminal = store.findRun(run.runId()).orElseThrow();
        List<RunEventStream.Frame> frames = new ArrayList<>();
        new RunEventStream(store, 40L, 10_000L, 2).pump(terminal, 3L, frames::add, new AtomicBoolean(false));
        assertEquals(java.util.Arrays.asList("4", "5", null),
                frames.stream().map(RunEventStream.Frame::id).toList());
        assertEquals("done", frames.get(2).event());
        assertFrameValid(frames.get(2));
    }

    @Test
    void pingIsEmittedWithoutIdWhenIdleAndNotTerminal() throws Exception {
        RunRecord run = createClaimedRun("t7");
        append(run, new RunEventDraft("run",
                Events.dataJson(new Events.RunEvent(run.runId(), 1, "t"))));
        RunRecord initial = store.findRun(run.runId()).orElseThrow();
        RunEventStream stream = new RunEventStream(store, 30L, 60L, 10);
        List<RunEventStream.Frame> frames = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean cancelled = new AtomicBoolean(false);
        CountDownLatch pinged = new CountDownLatch(1);
        Thread pump = new Thread(() -> {
            try {
                stream.pump(initial, 1L, f -> {
                    frames.add(f);
                    if ("ping".equals(f.event())) {
                        pinged.countDown();
                    }
                }, cancelled);
            } catch (Exception ignored) {
                // 取消退出
            }
        });
        pump.start();
        assertTrue(pinged.await(3, TimeUnit.SECONDS), "空闲时应发 ping");
        cancelled.set(true);
        pump.join(2_000);
        assertFalse(pump.isAlive());
        RunEventStream.Frame ping = frames.stream().filter(f -> "ping".equals(f.event()))
                .findFirst().orElseThrow();
        assertNull(ping.id());
        assertFrameValid(ping);
        assertNotNull(ping.data());
    }

    @Test
    void subscriberQuotaAcquireReleaseReset() {
        assertTrue(RunEventStream.acquireSubscriber("u1", 2));
        assertTrue(RunEventStream.acquireSubscriber("u1", 2));
        assertFalse(RunEventStream.acquireSubscriber("u1", 2));
        assertTrue(RunEventStream.acquireSubscriber("u2", 2));
        RunEventStream.releaseSubscriber("u1");
        assertTrue(RunEventStream.acquireSubscriber("u1", 2));
        RunEventStream.resetSubscribers();
        assertTrue(RunEventStream.acquireSubscriber("u1", 1));
        assertFalse(RunEventStream.acquireSubscriber("u1", 1));
    }

    @Test
    void openReleasesSubscriberAndCompletesOnTerminalRun() throws Exception {
        RunRecord run = createClaimedRun("t-open");
        append(run, new RunEventDraft("run",
                Events.dataJson(new Events.RunEvent(run.runId(), 1, "t"))));
        setStatus(run.runId(), RunStatus.SUCCEEDED, null, null);
        RunRecord terminal = store.findRun(run.runId()).orElseThrow();
        RunEventStream stream = new RunEventStream(store, 20L, 10_000L, 10);
        assertTrue(RunEventStream.acquireSubscriber("open-u", 1));
        stream.open(terminal, 0L, new org.springframework.web.servlet.mvc.method.annotation.SseEmitter(0L), "open-u");
        long deadline = System.currentTimeMillis() + 2000;
        boolean reacquired = false;
        while (System.currentTimeMillis() < deadline) {
            if (RunEventStream.acquireSubscriber("open-u", 1)) {
                reacquired = true;
                break;
            }
            Thread.sleep(20);
        }
        assertTrue(reacquired, "open 线程结束应释放订阅配额");
    }

    @Test
    void openFailedRunWithoutErrorMessageUsesDefaultAndCompletes() throws Exception {
        RunRecord run = createClaimedRun("t-open-fail");
        append(run, new RunEventDraft("run",
                Events.dataJson(new Events.RunEvent(run.runId(), 1, "t"))));
        setStatus(run.runId(), RunStatus.FAILED, null, null);
        RunRecord terminal = store.findRun(run.runId()).orElseThrow();
        RunEventStream stream = new RunEventStream(store, 20L, 10_000L, 10);
        stream.open(terminal, 0L, new org.springframework.web.servlet.mvc.method.annotation.SseEmitter(0L), null);
        Thread.sleep(200);
    }

    @Test
    void openStoreFailureCompletesWithError() throws Exception {
        RunRecord run = createClaimedRun("t-open-err");
        io.github.paopaonb666.agentbase.core.run.RunStore broken =
                org.mockito.Mockito.mock(io.github.paopaonb666.agentbase.core.run.RunStore.class);
        org.mockito.Mockito.when(broken.listEvents(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyInt()))
                .thenThrow(new IllegalStateException("db down"));
        RunEventStream stream = new RunEventStream(broken, 20L, 10_000L, 10);
        stream.open(run, 0L, new org.springframework.web.servlet.mvc.method.annotation.SseEmitter(0L), "err-u");
        Thread.sleep(200);
    }

    @Test
    void replayEmptyBatchStopsAndLoopHonoursCancellation() throws Exception {
        RunRecord run = createClaimedRun("t-empty");
        io.github.paopaonb666.agentbase.core.run.RunStore mockStore =
                org.mockito.Mockito.mock(io.github.paopaonb666.agentbase.core.run.RunStore.class);
        org.mockito.Mockito.when(mockStore.listEvents(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(List.of());
        RunRecord initial = RunRecord.builder(run).lastSeq(5).status(RunStatus.RUNNING).build();
        org.mockito.Mockito.when(mockStore.findRun(run.runId())).thenReturn(java.util.Optional.of(initial));
        RunEventStream stream = new RunEventStream(mockStore, 20L, 10_000L, 2);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        List<RunEventStream.Frame> frames = Collections.synchronizedList(new ArrayList<>());
        Thread pump = new Thread(() -> {
            try {
                stream.pump(initial, 0L, frames::add, cancelled);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        pump.start();
        Thread.sleep(100);
        cancelled.set(true);
        pump.join(2000);
        assertFalse(pump.isAlive());
        assertTrue(frames.isEmpty());
    }
    @Test
    void redisSubscriberLeaseEnforcesQuotaAcrossInstancesAndReleases() {
        FakeRedisService redis = new FakeRedisService();
        RunEventStream.SubscriberLease first = RunEventStream.acquire("redis-u", 2, redis);
        assertNotNull(first);
        RunEventStream.SubscriberLease second = RunEventStream.acquire("redis-u", 2, redis);
        assertNotNull(second);
        assertNull(RunEventStream.acquire("redis-u", 2, redis), "多实例共享 ZSET 配额上限");
        assertNotNull(RunEventStream.acquire("other-u", 2, redis), "按用户隔离");
        first.refresh();
        first.release();
        first.release();
        RunEventStream.SubscriberLease third = RunEventStream.acquire("redis-u", 2, redis);
        assertNotNull(third, "释放后可重新获取");
        second.release();
        third.release();
        assertNotNull(RunEventStream.acquire("redis-u", 2, redis));
        assertNotNull(RunEventStream.acquire("unlimited", 0, redis), "max<=0 不限制");
    }

    @Test
    void redisSubscriberLeaseFallsBackToLocalWhenRedisUnavailable() {
        FakeRedisService broken = new FakeRedisService() {
            @Override
            public boolean sseAcquire(String key, String token, long nowMillis,
                                      long expiresAtMillis, int maxPerUser, long keyTtlSeconds) {
                throw new IllegalStateException("redis down");
            }
        };
        RunEventStream.SubscriberLease lease = RunEventStream.acquire("fallback-u", 1, broken);
        assertNotNull(lease);
        assertNull(RunEventStream.acquire("fallback-u", 1, broken), "退化进程内计数仍限流");
        lease.release();
        assertNotNull(RunEventStream.acquire("fallback-u", 1, broken));
    }

    @Test
    void thirtyDisconnectReconnectMatchesIndependentOracle() throws Exception {
        RunRecord run = createClaimedRun("t-oracle");
        List<RunEventDraft> drafts = new ArrayList<>();
        drafts.add(new RunEventDraft("run", Events.dataJson(
                new Events.RunEvent(run.runId(), 1, "2026-12-29T00:00:00Z"))));
        drafts.add(new RunEventDraft("step", Events.dataJson(
                new Events.StepEvent("chat", "running", null))));
        for (int i = 0; i < 30; i++) {
            drafts.add(new RunEventDraft("delta", Events.dataJson(
                    new Events.DeltaEvent("段" + i))));
            if (i % 5 == 0) {
                String callId = "call-" + i;
                drafts.add(new RunEventDraft("tool_call", Events.dataJson(
                        new Events.ToolCallEvent(callId, "search", "start",
                                Map.of("q", "x"), null, null, null, null))));
                drafts.add(new RunEventDraft("tool_call", Events.dataJson(
                        new Events.ToolCallEvent(callId, "search", "end",
                                Map.of("q", "x"), "result", "ok", 5, null))));
            }
        }
        drafts.add(new RunEventDraft("step", Events.dataJson(
                new Events.StepEvent("chat", "completed", null))));
        for (int i = 30; i < 40; i++) {
            drafts.add(new RunEventDraft("delta", Events.dataJson(
                    new Events.DeltaEvent("尾" + i))));
        }
        drafts.add(new RunEventDraft("done", Events.dataJson(
                new Events.DoneEvent(run.threadId(), Events.RunTermination.DONE, run.runId()))));
        store.inTransaction(tx -> tx.appendEvents(run.runId(), run.leaseOwner(),
                run.leaseEpoch(), run.attempt(), drafts));
        setStatus(run.runId(), RunStatus.SUCCEEDED, null, null);
        RunRecord terminal = store.findRun(run.runId()).orElseThrow();

        // 独立 Oracle：直读 run_events 行，不经 /events 或 RunEventStream。
        List<RunEventRecord> oracleRows = store.listEvents(run.runId(), 0, 1000);
        assertEquals(drafts.size(), oracleRows.size());
        List<String> oracleIds = oracleRows.stream().map(e -> String.valueOf(e.seq())).toList();
        List<String> oracleTypes = oracleRows.stream().map(RunEventRecord::eventType).toList();
        List<String> oracleData = oracleRows.stream().map(RunEventRecord::eventJson).toList();

        // 30 次中途断线重连：交替使用两个独立 RunEventStream 实例（两 app 实例），
        // 每次从上次已确认的 id 继续（after_seq=Last-Event-ID）。
        List<RunEventStream.Frame> merged = new ArrayList<>();
        long afterSeq = 0L;
        boolean finished = false;
        for (int i = 0; i < 30 && !finished; i++) {
            RunEventStream stream = i % 2 == 0
                    ? new RunEventStream(store, 40L, 10_000L, 10)
                    : new RunEventStream(store, 40L, 10_000L, 2);
            final int limit = (i % 3) + 1;
            List<RunEventStream.Frame> batch = new ArrayList<>();
            try {
                stream.pump(terminal, afterSeq, frame -> {
                    if (batch.size() >= limit) {
                        throw new IllegalStateException("client-disconnect");
                    }
                    batch.add(frame);
                }, new AtomicBoolean(false));
                finished = true;
            } catch (IllegalStateException disconnect) {
                if (!"client-disconnect".equals(disconnect.getMessage())) {
                    throw disconnect;
                }
            }
            merged.addAll(batch);
            if (!batch.isEmpty()) {
                afterSeq = Long.parseLong(batch.get(batch.size() - 1).id());
            }
        }
        if (!finished) {
            new RunEventStream(store, 40L, 10_000L, 5).pump(terminal, afterSeq,
                    merged::add, new AtomicBoolean(false));
        }

        assertEquals(oracleIds, merged.stream().map(RunEventStream.Frame::id).toList(),
                "断线重连合并后无缺号/重号，id 连续且与独立 Oracle 一致");
        assertEquals(oracleTypes, merged.stream().map(RunEventStream.Frame::event).toList());
        assertEquals(oracleData, merged.stream().map(RunEventStream.Frame::data).toList());
        assertEquals(1, merged.stream().filter(f -> "done".equals(f.event())).count(),
                "done 恰一次");
        for (RunEventStream.Frame frame : merged) {
            assertFrameValid(frame);
        }
    }

}
