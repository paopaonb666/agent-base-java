package io.github.paopaonb666.agentbase.extensions.taskqueue;

import java.lang.reflect.Constructor;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphBuilder;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.InMemoryCheckpointer;
import io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileInfo;
import io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileStore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** TaskHandlers：四类任务的分派、校验与成功路径。 */
class TaskHandlersTest {

    private static AgentRuntime runtime(Settings settings, Object memory, Object fileStore,
                                        Object checkpointer, Map<String, AgentModule> modules)
            throws Exception {
        Constructor<AgentRuntime> ctor = AgentRuntime.class.getDeclaredConstructor(
                Settings.class, io.github.paopaonb666.agentbase.core.llm.ModelRuntime.class,
                Map.class, io.github.paopaonb666.agentbase.core.tools.ToolPool.class,
                io.github.paopaonb666.agentbase.core.graph.Checkpointer.class,
                io.github.paopaonb666.agentbase.extensions.toollog.ToolCallRecorder.class,
                io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileStore.class,
                AgentModule.MemoryServicePort.class,
                io.github.paopaonb666.agentbase.core.storage.CoreStore.class,
                AgentModule.PlanStorePort.class);
        ctor.setAccessible(true);
        return ctor.newInstance(settings, null, modules, null, checkpointer, null,
                fileStore, memory, null, null);
    }

    private static AgentModule module(String name) {
        return new AgentModule() {
            @Override public String name() { return name; }
            @Override public String description() { return "stub"; }
            @Override public CompiledGraph buildGraph(ModuleContext ctx) {
                return GraphBuilder.singleNode(name, (state, nodeCtx) -> Map.of(), ctx.checkpointer());
            }
            @Override public List<io.github.paopaonb666.agentbase.core.tools.AgentTool> getTools() {
                return List.of();
            }
        };
    }

    private static TaskMessage message(String type, Map<String, Object> payload) {
        return new TaskMessage(1L, type, payload, "m1", Map.of(), 0, "{}");
    }

    @Test
    void buildRegistersAllFourTaskTypes() {
        Map<String, TaskHandler> handlers = TaskHandlers.build(null);
        assertEquals(List.of("memory_capture", "ingest", "scheduler", "retention"),
                List.copyOf(handlers.keySet()));
    }

    @Test
    void memoryCaptureSkipsWhenUnavailableOrMissingThread() throws Exception {
        Settings s = Settings.load(Map.of("ENV", "development"), null);
        TaskHandlers.build(runtime(s, null, null, null, Map.of()))
                .get("memory_capture").handle(message("memory_capture", Map.of("thread_id", "chat:t1")));

        AgentModule.MemoryServicePort memory = Mockito.mock(AgentModule.MemoryServicePort.class);
        Mockito.when(memory.captureReady()).thenReturn(false);
        TaskHandlers.build(runtime(s, memory, null, null, Map.of()))
                .get("memory_capture").handle(message("memory_capture", Map.of("thread_id", "chat:t1")));
        Mockito.verify(memory, Mockito.never()).captureTurn(Mockito.anyString(), Mockito.anyString(),
                Mockito.anyString(), Mockito.anyList(), Mockito.anyBoolean(), Mockito.anyInt());

        Mockito.when(memory.captureReady()).thenReturn(true);
        TaskQueueError error = assertThrows(TaskQueueError.class, () ->
                TaskHandlers.build(runtime(s, memory, null, null, Map.of()))
                        .get("memory_capture").handle(message("memory_capture", Map.of())));
        assertTrue(error.getMessage().contains("missing thread_id"));
    }

    @Test
    void memoryCaptureReadsSnapshotAndCallsMemory() throws Exception {
        Settings s = Settings.load(Map.of("ENV", "development"), null);
        InMemoryCheckpointer cp = new InMemoryCheckpointer();
        cp.put("chat:t1", new GraphState(List.of(UserMessage.from("hello")), Map.of()));
        AgentModule.MemoryServicePort memory = Mockito.mock(AgentModule.MemoryServicePort.class);
        Mockito.when(memory.captureReady()).thenReturn(true);
        AgentRuntime rt = runtime(s, memory, null, cp, Map.of("chat", module("chat")));
        TaskHandlers.build(rt).get("memory_capture").handle(message("memory_capture",
                Map.of("user_id", "u1", "agent_id", "chat", "thread_id", "chat:t1")));
        Mockito.verify(memory).captureTurn(Mockito.eq("u1"), Mockito.eq("chat"),
                Mockito.eq("chat:t1"), Mockito.argThat(messages -> messages.size() == 1),
                Mockito.eq(false), Mockito.eq(0));

        // 空快照直接返回，不调用记忆。
        AgentModule.MemoryServicePort emptyMemory = Mockito.mock(AgentModule.MemoryServicePort.class);
        Mockito.when(emptyMemory.captureReady()).thenReturn(true);
        AgentRuntime emptyRt = runtime(s, emptyMemory, null, new InMemoryCheckpointer(),
                Map.of("chat", module("chat")));
        TaskHandlers.build(emptyRt).get("memory_capture").handle(message("memory_capture",
                Map.of("thread_id", "chat:missing")));
        Mockito.verify(emptyMemory, Mockito.never()).captureTurn(Mockito.anyString(), Mockito.anyString(),
                Mockito.anyString(), Mockito.anyList(), Mockito.anyBoolean(), Mockito.anyInt());
    }

    @Test
    void ingestValidatesAndIngestsDocument() throws Exception {
        Settings s = Settings.load(Map.of("ENV", "development"), null);
        TaskHandlers.build(runtime(s, null, null, null, Map.of()))
                .get("ingest").handle(message("ingest", Map.of("file_id", "f1")));

        AgentModule.MemoryServicePort memory = Mockito.mock(AgentModule.MemoryServicePort.class);
        TaskQueueError missing = assertThrows(TaskQueueError.class, () ->
                TaskHandlers.build(runtime(s, memory, null, null, Map.of()))
                        .get("ingest").handle(message("ingest", Map.of())));
        assertTrue(missing.getMessage().contains("missing file_id"));

        TaskQueueError noStore = assertThrows(TaskQueueError.class, () ->
                TaskHandlers.build(runtime(s, memory, null, null, Map.of()))
                        .get("ingest").handle(message("ingest", Map.of("file_id", "f1"))));
        assertTrue(noStore.getMessage().contains("file store unavailable"));

        UploadedFileStore store = Mockito.mock(UploadedFileStore.class);
        Mockito.when(store.getMany(List.of("missing"))).thenReturn(List.of());
        TaskHandlers.build(runtime(s, memory, store, null, Map.of()))
                .get("ingest").handle(message("ingest", Map.of("file_id", "missing")));
        Mockito.verify(memory, Mockito.never()).ingestDocument(Mockito.anyString(), Mockito.anyString(),
                Mockito.anyString(), Mockito.anyString(), Mockito.anyString());

        UploadedFileInfo blank = new UploadedFileInfo("blank", "", "chat", "u1", "a.txt", "txt",
                null, null, false, 0, "", "   ", new byte[0]);
        Mockito.when(store.getMany(List.of("blank"))).thenReturn(List.of(blank));
        TaskHandlers.build(runtime(s, memory, store, null, Map.of()))
                .get("ingest").handle(message("ingest", Map.of("file_id", "blank")));
        Mockito.verify(memory, Mockito.never()).ingestDocument(Mockito.anyString(), Mockito.anyString(),
                Mockito.anyString(), Mockito.anyString(), Mockito.anyString());

        UploadedFileInfo info = new UploadedFileInfo("f1", "", "chat", "u1", "a.txt", "txt",
                null, null, false, 5, "", "hello", new byte[0]);
        Mockito.when(store.getMany(List.of("f1"))).thenReturn(List.of(info));
        TaskHandlers.build(runtime(s, memory, store, null, Map.of()))
                .get("ingest").handle(message("ingest", Map.of(
                        "file_id", "f1", "user_id", "u1", "agent_id", "chat", "thread_id", "chat:t1")));
        Mockito.verify(memory).ingestDocument("f1", "u1", "chat", "hello", "chat:t1");
    }

    @Test
    void schedulerDispatchesKnownJobsAndRejectsUnknown() throws Exception {
        Settings s = Settings.load(Map.of("ENV", "development"), null);
        AgentRuntime rt = runtime(s, null, null, null, Map.of());
        Map<String, TaskHandler> handlers = TaskHandlers.build(rt);
        handlers.get("scheduler").handle(message("scheduler", Map.of("job_type", "noop")));
        handlers.get("scheduler").handle(message("scheduler", Map.of("type", "noop")));
        handlers.get("scheduler").handle(message("scheduler", Map.of("job_type", "memory_nightly_capture",
                "params", Map.of("user_ids", List.of("u1"), "since_hours", 1))));
        handlers.get("scheduler").handle(message("scheduler", Map.of("job_type", "memory_nightly_capture")));
        handlers.get("scheduler").handle(message("scheduler", Map.of("job_type", "miner_batch",
                "params", Map.of("goals", List.of("g1"), "user_id", "u1"))));
        handlers.get("scheduler").handle(message("scheduler", Map.of("job_type", "thread_retention",
                "params", Map.of("dry_run", true))));
        handlers.get("scheduler").handle(message("scheduler", Map.of("job_type", "audit_retention",
                "params", Map.of("dry_run", "true"))));
        TaskQueueError error = assertThrows(TaskQueueError.class, () ->
                handlers.get("scheduler").handle(message("scheduler", Map.of("job_type", "nope"))));
        assertTrue(error.getMessage().contains("unknown job_type"));
    }

    @Test
    void retentionDispatchesOrphansAndRetentionJobs() throws Exception {
        Settings s = Settings.load(Map.of("ENV", "development"), null);
        UploadedFileStore store = Mockito.mock(UploadedFileStore.class);
        AgentRuntime rt = runtime(s, null, store, null, Map.of());
        Map<String, TaskHandler> handlers = TaskHandlers.build(rt);
        handlers.get("retention").handle(message("retention", Map.of("kind", "orphans")));
        Mockito.verify(store).purgeOrphans();

        handlers.get("retention").handle(message("retention", Map.of("kind", "thread_retention",
                "dry_run", true)));
        handlers.get("retention").handle(message("retention", Map.of("kind", "audit_retention",
                "dry_run", true)));
        TaskQueueError error = assertThrows(TaskQueueError.class, () ->
                handlers.get("retention").handle(message("retention", Map.of("kind", "nope"))));
        assertTrue(error.getMessage().contains("unknown kind"));
    }
}
