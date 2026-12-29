package io.github.paopaonb666.agentbase.extensions.scheduler;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.graph.CompactionService;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.Checkpointer;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.RunConfig;
import io.github.paopaonb666.agentbase.core.storage.CoreStore;
import io.github.paopaonb666.agentbase.core.storage.ThreadIndexRecord;
import io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileStore;
import io.github.paopaonb666.agentbase.extensions.redissvc.FakeRedisService;
import io.github.paopaonb666.agentbase.extensions.toollog.ToolCallRecorder;
import io.github.paopaonb666.agentbase.toolkit.mcp.McpSources;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Constructor;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 调度器内置任务运行器测试：memory_nightly_capture / miner_batch /
 * thread_retention / audit_retention 的闸门、锁、失败隔离与参数解析。
 */
class SchedulerJobsTest {

    private static final double DAY = 86400.0;

    private static AgentRuntime runtime(Settings settings, Map<String, AgentModule> modules,
                                        Checkpointer checkpointer, ToolCallRecorder recorder,
                                        UploadedFileStore fileStore,
                                        AgentModule.MemoryServicePort memory,
                                        CoreStore threadIndex,
                                        io.github.paopaonb666.agentbase.extensions.redissvc.RedisService redis)
            throws Exception {
        Constructor<AgentRuntime> ctor = AgentRuntime.class.getDeclaredConstructor(
                Settings.class, io.github.paopaonb666.agentbase.core.llm.ModelRuntime.class,
                Map.class, io.github.paopaonb666.agentbase.core.tools.ToolPool.class,
                Checkpointer.class, ToolCallRecorder.class, UploadedFileStore.class,
                AgentModule.MemoryServicePort.class, CoreStore.class,
                AgentModule.PlanStorePort.class, McpSources.McpAssembly.class,
                CompactionService.class,
                io.github.paopaonb666.agentbase.extensions.redissvc.RedisService.class);
        ctor.setAccessible(true);
        return ctor.newInstance(settings, null, modules, null, checkpointer, recorder,
                fileStore, memory, threadIndex, null, null, null, redis);
    }

    private static Settings settings(Map<String, String> env) {
        return Settings.load(env, null);
    }

    private static AgentModule moduleReturning(String name, CompiledGraph graph) {
        return new AgentModule() {
            @Override public String name() { return name; }
            @Override public String description() { return "stub"; }
            @Override public CompiledGraph buildGraph(ModuleContext ctx) { return graph; }
            @Override public List<io.github.paopaonb666.agentbase.core.tools.AgentTool> getTools() {
                return List.of();
            }
        };
    }

    private static ThreadIndexRecord entry(String threadId, double updatedAt) {
        return new ThreadIndexRecord(threadId, "u1", "chat", "t", updatedAt, updatedAt);
    }

    // ── 任务类型注册表 ──────────────────────────────────────────────────

    @Test
    void builtinJobTypesAreRegistered() throws Exception {
        for (String type : List.of("noop", "memory_nightly_capture", "miner_batch",
                "thread_retention", "audit_retention")) {
            assertTrue(JobRunners.has(type), type);
        }
        assertEquals("ok", JobRunners.get("noop").run(null, Map.of()));
    }

    // ── memory_nightly_capture ──────────────────────────────────────────

    @Test
    void memoryCaptureUnavailableYieldsReason() throws Exception {
        AgentRuntime rt = runtime(settings(Map.of()), Map.of(), null, null, null, null, null, null);
        Map<String, Object> out = SchedulerJobs.runMemoryCapture(rt, List.of("u1"), 0.0, false);
        assertEquals("pipeline_unavailable", out.get("reason"));
        assertEquals(0, out.get("processed"));

        AgentModule.MemoryServicePort notReady = mock(AgentModule.MemoryServicePort.class);
        when(notReady.captureReady()).thenReturn(false);
        AgentRuntime rt2 = runtime(settings(Map.of()), Map.of(), null, null, null,
                notReady, null, null);
        assertEquals("pipeline_unavailable",
                SchedulerJobs.runMemoryCapture(rt2, List.of("u1"), 0.0, false).get("reason"));
    }

    @Test
    void memoryCaptureRequiresThreadIndex() throws Exception {
        AgentModule.MemoryServicePort memory = mock(AgentModule.MemoryServicePort.class);
        when(memory.captureReady()).thenReturn(true);
        AgentRuntime rt = runtime(settings(Map.of()), Map.of(), null, null, null,
                memory, null, null);
        assertThrows(IllegalStateException.class,
                () -> SchedulerJobs.runMemoryCapture(rt, List.of("u1"), 0.0, false));
    }

    @Test
    void memoryCaptureDryRunCountsWithoutCallingPipeline() throws Exception {
        AgentModule.MemoryServicePort memory = mock(AgentModule.MemoryServicePort.class);
        when(memory.captureReady()).thenReturn(true);
        CoreStore index = mock(CoreStore.class);
        double now = System.currentTimeMillis() / 1000.0;
        when(index.listThreadIndexes("u1", null, 500)).thenReturn(List.of(
                entry("chat:old", now - 7200), entry("chat:new", now - 60)));
        AgentRuntime rt = runtime(settings(Map.of()), Map.of(), null, null, null,
                memory, index, null);
        Map<String, Object> out = SchedulerJobs.runMemoryCapture(
                rt, List.of("u1"), now - 3600, true);
        assertEquals(1, out.get("processed"));
        assertEquals(1, out.get("skipped"));
        assertEquals(0, out.get("failed"));
        verify(memory, never()).captureTurn(anyString(), anyString(), anyString(),
                anyList(), anyBoolean(), anyInt());
    }

    @Test
    void memoryCaptureProcessesAndIsolatesFailures() throws Exception {
        AgentModule.MemoryServicePort memory = mock(AgentModule.MemoryServicePort.class);
        when(memory.captureReady()).thenReturn(true);
        when(memory.captureTurn(eq("u1"), eq("chat"), eq("chat:t1"), anyList(), eq(true), eq(0)))
                .thenReturn(Map.of("candidates", 1));
        when(memory.captureTurn(eq("u1"), eq("chat"), eq("chat:t4"), anyList(), eq(true), eq(0)))
                .thenReturn(null);

        CompiledGraph graph = mock(CompiledGraph.class);
        when(graph.getState(any(RunConfig.class))).thenAnswer(inv -> {
            RunConfig cfg = inv.getArgument(0);
            if ("chat:t3".equals(cfg.threadId())) {
                throw new IllegalStateException("snapshot boom");
            }
            if ("chat:t2".equals(cfg.threadId())) {
                return new GraphState(List.of(), Map.of());
            }
            return new GraphState(List.of(UserMessage.from("hi")), Map.of());
        });
        CoreStore index = mock(CoreStore.class);
        double now = System.currentTimeMillis() / 1000.0;
        when(index.listThreadIndexes("u1", null, 500)).thenReturn(List.of(
                entry("chat:t1", now), entry("chat:t2", now),
                entry("chat:t3", now), entry("chat:t4", now)));
        AgentRuntime rt = runtime(settings(Map.of()), Map.of("chat", moduleReturning("chat", graph)),
                null, null, null, memory, index, null);
        Map<String, Object> out = SchedulerJobs.runMemoryCapture(
                rt, List.of("u1"), now - 3600, false);
        assertEquals(1, out.get("processed"));
        assertEquals(2, out.get("skipped"));
        assertEquals(1, out.get("failed"));
    }

    @Test
    void memoryCaptureYieldsWhenLockHeld() throws Exception {
        AgentModule.MemoryServicePort memory = mock(AgentModule.MemoryServicePort.class);
        when(memory.captureReady()).thenReturn(true);
        CoreStore index = mock(CoreStore.class);
        FakeRedisService redis = new FakeRedisService();
        assertNotNull(redis.acquireLock(SchedulerJobs.NIGHTLY_LOCK, 60, 0.0));
        AgentRuntime rt = runtime(settings(Map.of()), Map.of(), null, null, null,
                memory, index, redis);
        Map<String, Object> out = SchedulerJobs.runMemoryCapture(
                rt, List.of("u1"), 0.0, false);
        assertEquals("locked", out.get("reason"));
        assertEquals(0, out.get("processed"));
        verify(index, never()).listThreadIndexes(anyString(), any(), anyInt());
    }

    @Test
    void memoryCaptureParamsParsing() throws Exception {
        AgentModule.MemoryServicePort memory = mock(AgentModule.MemoryServicePort.class);
        when(memory.captureReady()).thenReturn(true);
        CoreStore index = mock(CoreStore.class);
        when(index.listThreadIndexes(anyString(), any(), anyInt())).thenReturn(List.of());
        AgentRuntime rt = runtime(settings(Map.of()), Map.of(), null, null, null,
                memory, index, null);
        SchedulerJobs.runMemoryNightlyCapture(rt, Map.of(
                "user_ids", List.of("u1", " "), "since_hours", 2));
        verify(index).listThreadIndexes("u1", null, 500);
        SchedulerJobs.runMemoryNightlyCapture(rt, Map.of());
        verify(index).listThreadIndexes("default", null, 500);
    }

    // ── miner_batch ─────────────────────────────────────────────────────

    @Test
    void minerBatchDisabledModuleYieldsReason() throws Exception {
        AgentRuntime rt = runtime(settings(Map.of()), Map.of(), null, null, null, null, null, null);
        Map<String, Object> out = SchedulerJobs.runMinerBatch(rt, List.of("目标"), "default");
        assertEquals("miner_disabled", out.get("reason"));
    }

    @Test
    void minerBatchSkipsFinishedAndRunsGoals() throws Exception {
        CompiledGraph graph = mock(CompiledGraph.class);
        AtomicInteger stateCalls = new AtomicInteger();
        when(graph.getState(any(RunConfig.class))).thenAnswer(inv -> {
            if (stateCalls.getAndIncrement() == 0) {
                return new GraphState(List.of(), Map.of("finished", true));
            }
            return null;
        });
        when(graph.invoke(any(GraphState.class), any(RunConfig.class)))
                .thenReturn(new GraphState(List.of(AiMessage.from("report-A")), Map.of()));
        AgentRuntime rt = runtime(settings(Map.of()),
                Map.of("miner", moduleReturning("miner", graph)),
                null, null, null, null, null, null);
        Map<String, Object> out = SchedulerJobs.runMinerBatch(
                rt, List.of("挖掘A", "挖掘B"), "alice");
        assertEquals(1, out.get("processed"));
        assertEquals(1, out.get("skipped"));
        assertEquals(0, out.get("failed"));
        assertEquals("report-A", out.get("last_report"));
        ArgumentCaptor<RunConfig> configs = ArgumentCaptor.forClass(RunConfig.class);
        verify(graph).invoke(any(GraphState.class), configs.capture());
        assertEquals("alice", configs.getValue().userId());
        assertTrue(configs.getValue().threadId().startsWith("miner:batch-"));
    }

    @Test
    void minerBatchFailureDoesNotBreakOthers() throws Exception {
        CompiledGraph graph = mock(CompiledGraph.class);
        when(graph.getState(any(RunConfig.class))).thenReturn(null);
        AtomicInteger invokes = new AtomicInteger();
        when(graph.invoke(any(GraphState.class), any(RunConfig.class))).thenAnswer(inv -> {
            if (invokes.incrementAndGet() == 2) {
                throw new IllegalStateException("图执行炸了");
            }
            return new GraphState(List.of(AiMessage.from("report")), Map.of());
        });
        AgentRuntime rt = runtime(settings(Map.of()),
                Map.of("miner", moduleReturning("miner", graph)),
                null, null, null, null, null, null);
        Map<String, Object> out = SchedulerJobs.runMinerBatch(
                rt, List.of("A", "B", "C"), "default");
        assertEquals(2, out.get("processed"));
        assertEquals(1, out.get("failed"));
    }

    @Test
    void minerBatchYieldsWhenLockHeld() throws Exception {
        CompiledGraph graph = mock(CompiledGraph.class);
        AgentModule miner = moduleReturning("miner", graph);
        FakeRedisService redis = new FakeRedisService();
        assertNotNull(redis.acquireLock(SchedulerJobs.MINER_LOCK, 60, 0.0));
        AgentRuntime rt = runtime(settings(Map.of()), Map.of("miner", miner),
                null, null, null, null, null, redis);
        Map<String, Object> out = SchedulerJobs.runMinerBatch(rt, List.of("A"), "default");
        assertEquals("locked", out.get("reason"));
        verify(graph, never()).getState(any());
    }

    @Test
    void minerBatchRenewsLockHeartbeatAndReleases() throws Exception {
        CompiledGraph graph = mock(CompiledGraph.class);
        when(graph.getState(any(RunConfig.class))).thenReturn(null);
        when(graph.invoke(any(GraphState.class), any(RunConfig.class))).thenAnswer(inv -> {
            Thread.sleep(1200);
            return new GraphState(List.of(AiMessage.from("report")), Map.of());
        });
        AtomicInteger renews = new AtomicInteger();
        FakeRedisService redis = new FakeRedisService() {
            @Override
            public boolean renewLock(String key, String token, long ttlSeconds) {
                renews.incrementAndGet();
                return super.renewLock(key, token, ttlSeconds);
            }
        };
        Settings s = settings(Map.of("REDIS_LOCK_TTL_SECONDS", "3"));
        AgentRuntime rt = runtime(s, Map.of("miner", moduleReturning("miner", graph)),
                null, null, null, null, null, redis);
        Map<String, Object> out = SchedulerJobs.runMinerBatch(rt, List.of("A"), "default");
        assertEquals(1, out.get("processed"));
        assertTrue(renews.get() >= 1, "批跑期间应至少续租一次");
        assertNull(redis.get(SchedulerJobs.MINER_LOCK), "结束后锁已释放");
    }

    @Test
    void minerBatchParamsParsing() throws Exception {
        CompiledGraph graph = mock(CompiledGraph.class);
        when(graph.getState(any(RunConfig.class))).thenReturn(null);
        when(graph.invoke(any(GraphState.class), any(RunConfig.class)))
                .thenReturn(new GraphState(List.of(AiMessage.from("ok")), Map.of()));
        AgentRuntime rt = runtime(settings(Map.of()),
                Map.of("miner", moduleReturning("miner", graph)),
                null, null, null, null, null, null);
        SchedulerJobs.runMinerBatch(rt, Map.of(
                "goals", List.of("g1", " "), "user_id", "alice"));
        ArgumentCaptor<RunConfig> configs = ArgumentCaptor.forClass(RunConfig.class);
        verify(graph).invoke(any(GraphState.class), configs.capture());
        assertEquals("alice", configs.getValue().userId());
    }

    // ── thread_retention ────────────────────────────────────────────────

    private static Settings retentionSettings(boolean enabled, boolean dryRun, int batchSize) {
        return settings(Map.of(
                "RETENTION_ENABLED", String.valueOf(enabled),
                "RETENTION_DRY_RUN", String.valueOf(dryRun),
                "RETENTION_BATCH_SIZE", String.valueOf(batchSize)));
    }

    @Test
    void threadRetentionDisabledDeletesNothing() throws Exception {
        Checkpointer checkpointer = mock(Checkpointer.class);
        CoreStore index = mock(CoreStore.class);
        AgentRuntime rt = runtime(retentionSettings(false, false, 50), Map.of(),
                checkpointer, null, null, null, index, null);
        Map<String, Object> out = SchedulerJobs.runThreadRetention(rt, false);
        assertEquals("disabled", out.get("reason"));
        assertEquals(true, out.get("dry_run"));
        verify(index, never()).listIdleThreads(anyDouble(), anyInt());
        verify(checkpointer, never()).deleteThread(anyString());
    }

    @Test
    void threadRetentionDryRunCountsWithoutDeleting() throws Exception {
        Checkpointer checkpointer = mock(Checkpointer.class);
        CoreStore index = mock(CoreStore.class);
        double now = System.currentTimeMillis() / 1000.0;
        when(index.listIdleThreads(anyDouble(), eq(50))).thenReturn(List.of("chat:old1"));
        when(index.getThreadIndex("chat:old1")).thenReturn(entry("chat:old1", now - 120 * DAY));
        AgentRuntime rt = runtime(retentionSettings(true, true, 50), Map.of(),
                checkpointer, null, null, null, index, null);
        Map<String, Object> out = SchedulerJobs.runThreadRetention(rt, false);
        assertEquals(1, out.get("processed"));
        assertEquals(0, out.get("skipped"));
        assertEquals(0, out.get("failed"));
        assertEquals(true, out.get("dry_run"));
        verify(checkpointer, never()).deleteThread(anyString());
        verify(index, never()).deleteThreadIndex(anyString());
    }

    @Test
    void threadRetentionDeletesExpiredAcrossStores() throws Exception {
        Checkpointer checkpointer = mock(Checkpointer.class);
        CoreStore index = mock(CoreStore.class);
        UploadedFileStore fileStore = mock(UploadedFileStore.class);
        AgentModule.MemoryServicePort memory = mock(AgentModule.MemoryServicePort.class);
        double now = System.currentTimeMillis() / 1000.0;
        when(index.listIdleThreads(anyDouble(), eq(50)))
                .thenReturn(List.of("chat:old1", "chat:old2"));
        when(index.getThreadIndex("chat:old1")).thenReturn(entry("chat:old1", now - 120 * DAY));
        when(index.getThreadIndex("chat:old2")).thenReturn(entry("chat:old2", now - 200 * DAY));
        when(index.listNodes(anyString(), eq(false))).thenReturn(List.of());
        AgentRuntime rt = runtime(retentionSettings(true, false, 50), Map.of(),
                checkpointer, null, fileStore, memory, index, null);
        Map<String, Object> out = SchedulerJobs.runThreadRetention(rt, false);
        assertEquals(2, out.get("processed"));
        assertEquals(0, out.get("failed"));
        assertEquals(false, out.get("dry_run"));
        for (String threadId : List.of("chat:old1", "chat:old2")) {
            verify(checkpointer).deleteThread(threadId);
            verify(fileStore).deleteForThread(threadId);
            verify(memory).purgeThread(threadId, false);
            verify(index).deleteNodesForThread(threadId);
            verify(index).deletePlan(threadId);
            verify(index).deleteThreadIndex(threadId);
        }
    }

    @Test
    void threadRetentionRechecksActivityBeforeDeleting() throws Exception {
        Checkpointer checkpointer = mock(Checkpointer.class);
        CoreStore index = mock(CoreStore.class);
        double now = System.currentTimeMillis() / 1000.0;
        when(index.listIdleThreads(anyDouble(), eq(50)))
                .thenReturn(List.of("chat:old1", "chat:old2"));
        when(index.getThreadIndex("chat:old1")).thenReturn(entry("chat:old1", now - 120 * DAY));
        when(index.getThreadIndex("chat:old2")).thenReturn(entry("chat:old2", now));
        when(index.listNodes(anyString(), eq(false))).thenReturn(List.of());
        AgentRuntime rt = runtime(retentionSettings(true, false, 50), Map.of(),
                checkpointer, null, null, null, index, null);
        Map<String, Object> out = SchedulerJobs.runThreadRetention(rt, false);
        assertEquals(1, out.get("processed"));
        assertEquals(1, out.get("skipped"));
        verify(checkpointer).deleteThread("chat:old1");
        verify(checkpointer, never()).deleteThread("chat:old2");
    }

    @Test
    void threadRetentionRecheckFailureIsIsolated() throws Exception {
        Checkpointer checkpointer = mock(Checkpointer.class);
        CoreStore index = mock(CoreStore.class);
        double now = System.currentTimeMillis() / 1000.0;
        when(index.listIdleThreads(anyDouble(), eq(50)))
                .thenReturn(List.of("chat:old1", "chat:old2"));
        when(index.getThreadIndex("chat:old1")).thenThrow(new IllegalStateException("read boom"));
        when(index.getThreadIndex("chat:old2")).thenReturn(entry("chat:old2", now - 200 * DAY));
        when(index.listNodes(anyString(), eq(false))).thenReturn(List.of());
        AgentRuntime rt = runtime(retentionSettings(true, false, 50), Map.of(),
                checkpointer, null, null, null, index, null);
        Map<String, Object> out = SchedulerJobs.runThreadRetention(rt, false);
        assertEquals(1, out.get("processed"));
        assertEquals(1, out.get("failed"));
        verify(checkpointer).deleteThread("chat:old2");
        verify(checkpointer, never()).deleteThread("chat:old1");
    }

    @Test
    void threadRetentionSingleFailureKeepsIndexRow() throws Exception {
        Checkpointer checkpointer = mock(Checkpointer.class);
        CoreStore index = mock(CoreStore.class);
        UploadedFileStore fileStore = mock(UploadedFileStore.class);
        double now = System.currentTimeMillis() / 1000.0;
        when(index.listIdleThreads(anyDouble(), eq(50)))
                .thenReturn(List.of("chat:old1", "chat:old2"));
        when(index.getThreadIndex("chat:old1")).thenReturn(entry("chat:old1", now - 120 * DAY));
        when(index.getThreadIndex("chat:old2")).thenReturn(entry("chat:old2", now - 200 * DAY));
        when(index.listNodes(anyString(), eq(false))).thenReturn(List.of());
        org.mockito.Mockito.doThrow(new IllegalStateException("disk on fire"))
                .when(fileStore).deleteForThread("chat:old1");
        AgentRuntime rt = runtime(retentionSettings(true, false, 50), Map.of(),
                checkpointer, null, fileStore, null, index, null);
        Map<String, Object> out = SchedulerJobs.runThreadRetention(rt, false);
        assertEquals(1, out.get("processed"));
        assertEquals(1, out.get("failed"));
        verify(index, never()).deleteThreadIndex("chat:old1");
        verify(index).deleteThreadIndex("chat:old2");
    }

    @Test
    void threadRetentionSkipsTreeBusyThread() throws Exception {
        Checkpointer checkpointer = mock(Checkpointer.class);
        CoreStore index = mock(CoreStore.class);
        double now = System.currentTimeMillis() / 1000.0;
        when(index.listIdleThreads(anyDouble(), eq(50)))
                .thenReturn(List.of("chat:old1", "chat:old2"));
        when(index.getThreadIndex("chat:old1")).thenReturn(entry("chat:old1", now - 120 * DAY));
        when(index.getThreadIndex("chat:old2")).thenReturn(entry("chat:old2", now - 200 * DAY));
        when(index.listNodes(anyString(), eq(false))).thenReturn(List.of());
        FakeRedisService redis = new FakeRedisService() {
            @Override
            public String acquireLock(String key, long ttlSeconds, double acquireTimeoutSeconds) {
                if ("lock:tree:chat:old1".equals(key)) {
                    return null;
                }
                return super.acquireLock(key, ttlSeconds, acquireTimeoutSeconds);
            }
        };
        AgentRuntime rt = runtime(retentionSettings(true, false, 50), Map.of(),
                checkpointer, null, null, null, index, redis);
        Map<String, Object> out = SchedulerJobs.runThreadRetention(rt, false);
        assertEquals(1, out.get("processed"));
        assertEquals(1, out.get("skipped"));
        assertEquals(0, out.get("failed"));
        verify(checkpointer, never()).deleteThread("chat:old1");
        verify(checkpointer).deleteThread("chat:old2");
    }

    @Test
    void threadRetentionYieldsWhenLockHeldAndReleasesAfterRun() throws Exception {
        Checkpointer checkpointer = mock(Checkpointer.class);
        CoreStore index = mock(CoreStore.class);
        when(index.listIdleThreads(anyDouble(), anyInt())).thenReturn(List.of());
        FakeRedisService redis = new FakeRedisService();
        assertNotNull(redis.acquireLock(SchedulerJobs.THREAD_RETENTION_LOCK, 60, 0.0));
        AgentRuntime rt = runtime(retentionSettings(true, false, 50), Map.of(),
                checkpointer, null, null, null, index, redis);
        Map<String, Object> locked = SchedulerJobs.runThreadRetention(rt, false);
        assertEquals("locked", locked.get("reason"));
        assertEquals(false, locked.get("dry_run"));
        verify(index, never()).listIdleThreads(anyDouble(), anyInt());

        FakeRedisService free = new FakeRedisService();
        AgentRuntime rt2 = runtime(retentionSettings(true, false, 50), Map.of(),
                checkpointer, null, null, null, index, free);
        assertEquals(0, SchedulerJobs.runThreadRetention(rt2, false).get("processed"));
        assertNotNull(free.acquireLock(SchedulerJobs.THREAD_RETENTION_LOCK, 60, 0.0),
                "运行结束后锁已释放");
    }

    @Test
    void threadRetentionParamsCanOnlyForceDryRun() throws Exception {
        Checkpointer checkpointer = mock(Checkpointer.class);
        CoreStore index = mock(CoreStore.class);
        double now = System.currentTimeMillis() / 1000.0;
        when(index.listIdleThreads(anyDouble(), anyInt())).thenReturn(List.of("chat:old1"));
        when(index.getThreadIndex("chat:old1")).thenReturn(entry("chat:old1", now - 120 * DAY));
        AgentRuntime rt = runtime(retentionSettings(true, false, 50), Map.of(),
                checkpointer, null, null, null, index, null);
        Map<String, Object> forced = SchedulerJobs.runThreadRetention(
                rt, Map.of("dry_run", true));
        assertEquals(true, forced.get("dry_run"));
        verify(checkpointer, never()).deleteThread(anyString());

        AgentRuntime rt2 = runtime(retentionSettings(true, true, 50), Map.of(),
                checkpointer, null, null, null, index, null);
        Map<String, Object> configured = SchedulerJobs.runThreadRetention(
                rt2, Map.of("dry_run", false));
        assertEquals(true, configured.get("dry_run"));
        verify(checkpointer, never()).deleteThread(anyString());
    }

    @Test
    void threadRetentionStorageUnavailableYieldsReason() throws Exception {
        CoreStore index = mock(CoreStore.class);
        AgentRuntime noCheckpointer = runtime(retentionSettings(true, false, 50), Map.of(),
                null, null, null, null, index, null);
        assertEquals("storage_unavailable",
                SchedulerJobs.runThreadRetention(noCheckpointer, false).get("reason"));

        Checkpointer checkpointer = mock(Checkpointer.class);
        AgentRuntime noIndex = runtime(retentionSettings(true, false, 50), Map.of(),
                checkpointer, null, null, null, null, null);
        assertEquals("storage_unavailable",
                SchedulerJobs.runThreadRetention(noIndex, false).get("reason"));
    }

    // ── audit_retention ─────────────────────────────────────────────────

    private static Settings auditSettings(boolean enabled, boolean dryRun) {
        return settings(Map.of(
                "RETENTION_AUDIT_ENABLED", String.valueOf(enabled),
                "RETENTION_DRY_RUN", String.valueOf(dryRun),
                "RETENTION_AUDIT_DAYS", "30"));
    }

    @Test
    void auditRetentionDisabledYieldsReason() throws Exception {
        ToolCallRecorder recorder = mock(ToolCallRecorder.class);
        AgentModule.MemoryServicePort memory = mock(AgentModule.MemoryServicePort.class);
        AgentRuntime rt = runtime(auditSettings(false, false), Map.of(),
                null, recorder, null, memory, null, null);
        Map<String, Object> out = SchedulerJobs.runAuditRetention(rt, false);
        assertEquals("disabled", out.get("reason"));
        assertEquals(true, out.get("dry_run"));
        verify(recorder, never()).deleteOlderThan(anyDouble());
        verify(memory, never()).purgeAudit(anyDouble());
    }

    @Test
    void auditRetentionDryRunDoesNotDelete() throws Exception {
        ToolCallRecorder recorder = mock(ToolCallRecorder.class);
        AgentModule.MemoryServicePort memory = mock(AgentModule.MemoryServicePort.class);
        AgentRuntime rt = runtime(auditSettings(true, true), Map.of(),
                null, recorder, null, memory, null, null);
        Map<String, Object> out = SchedulerJobs.runAuditRetention(rt, false);
        assertEquals("dry_run", out.get("reason"));
        assertEquals(true, out.get("dry_run"));
        assertNotNull(out.get("cutoff"));
        verify(recorder, never()).deleteOlderThan(anyDouble());
        verify(memory, never()).purgeAudit(anyDouble());
    }

    @Test
    void auditRetentionDeletesAndReleasesLock() throws Exception {
        ToolCallRecorder recorder = mock(ToolCallRecorder.class);
        when(recorder.deleteOlderThan(anyDouble())).thenReturn(3L);
        AgentModule.MemoryServicePort memory = mock(AgentModule.MemoryServicePort.class);
        when(memory.purgeAudit(anyDouble()))
                .thenReturn(Map.of("memory_ops", 2, "memory_versions", 1));
        FakeRedisService redis = new FakeRedisService();
        AgentRuntime rt = runtime(auditSettings(true, false), Map.of(),
                null, recorder, null, memory, null, redis);
        Map<String, Object> out = SchedulerJobs.runAuditRetention(rt, false);
        assertEquals(3, out.get("tool_calls"));
        assertEquals(2, out.get("memory_ops"));
        assertEquals(1, out.get("memory_versions"));
        assertEquals(0, out.get("failed"));
        ArgumentCaptor<Double> cutoff = ArgumentCaptor.forClass(Double.class);
        verify(recorder).deleteOlderThan(cutoff.capture());
        double expected = System.currentTimeMillis() / 1000.0 - 30 * DAY;
        assertEquals(expected, cutoff.getValue(), 5.0);
        assertNotNull(redis.acquireLock(SchedulerJobs.AUDIT_RETENTION_LOCK, 10, 0.0),
                "锁已释放");
    }

    @Test
    void auditRetentionYieldsWhenLockHeld() throws Exception {
        ToolCallRecorder recorder = mock(ToolCallRecorder.class);
        AgentModule.MemoryServicePort memory = mock(AgentModule.MemoryServicePort.class);
        FakeRedisService redis = new FakeRedisService();
        assertNotNull(redis.acquireLock(SchedulerJobs.AUDIT_RETENTION_LOCK, 10, 0.0));
        AgentRuntime rt = runtime(auditSettings(true, false), Map.of(),
                null, recorder, null, memory, null, redis);
        Map<String, Object> out = SchedulerJobs.runAuditRetention(rt, false);
        assertEquals("locked", out.get("reason"));
        verify(recorder, never()).deleteOlderThan(anyDouble());
        verify(memory, never()).purgeAudit(anyDouble());
    }

    @Test
    void auditRetentionStorageUnavailableYieldsReason() throws Exception {
        AgentRuntime rt = runtime(auditSettings(true, false), Map.of(),
                null, null, null, null, null, null);
        assertEquals("storage_unavailable",
                SchedulerJobs.runAuditRetention(rt, false).get("reason"));
    }

    @Test
    void auditRetentionFailureIsolation() throws Exception {
        ToolCallRecorder recorder = mock(ToolCallRecorder.class);
        when(recorder.deleteOlderThan(anyDouble())).thenThrow(new IllegalStateException("boom"));
        AgentModule.MemoryServicePort memory = mock(AgentModule.MemoryServicePort.class);
        when(memory.purgeAudit(anyDouble()))
                .thenReturn(Map.of("memory_ops", 2, "memory_versions", 1));
        AgentRuntime rt = runtime(auditSettings(true, false), Map.of(),
                null, recorder, null, memory, null, null);
        Map<String, Object> out = SchedulerJobs.runAuditRetention(rt, false);
        assertEquals(1, out.get("failed"));
        assertEquals(2, out.get("memory_ops"));
        assertEquals(1, out.get("memory_versions"));

        ToolCallRecorder okRecorder = mock(ToolCallRecorder.class);
        when(okRecorder.deleteOlderThan(anyDouble())).thenReturn(4L);
        AgentModule.MemoryServicePort badMemory = mock(AgentModule.MemoryServicePort.class);
        when(badMemory.purgeAudit(anyDouble())).thenThrow(new IllegalStateException("mem boom"));
        AgentRuntime rt2 = runtime(auditSettings(true, false), Map.of(),
                null, okRecorder, null, badMemory, null, null);
        Map<String, Object> out2 = SchedulerJobs.runAuditRetention(rt2, false);
        assertEquals(1, out2.get("failed"));
        assertEquals(4, out2.get("tool_calls"));
    }

    @Test
    void auditRetentionParamsCanOnlyForceDryRun() throws Exception {
        ToolCallRecorder recorder = mock(ToolCallRecorder.class);
        AgentModule.MemoryServicePort memory = mock(AgentModule.MemoryServicePort.class);
        AgentRuntime rt = runtime(auditSettings(true, false), Map.of(),
                null, recorder, null, memory, null, null);
        Map<String, Object> forced = SchedulerJobs.runAuditRetention(
                rt, Map.of("dry_run", "true"));
        assertEquals("dry_run", forced.get("reason"));
        verify(recorder, never()).deleteOlderThan(anyDouble());

        AgentRuntime rt2 = runtime(auditSettings(true, true), Map.of(),
                null, recorder, null, memory, null, null);
        Map<String, Object> configured = SchedulerJobs.runAuditRetention(
                rt2, Map.of("dry_run", false));
        assertEquals("dry_run", configured.get("reason"));
        verify(recorder, never()).deleteOlderThan(anyDouble());
    }
}
