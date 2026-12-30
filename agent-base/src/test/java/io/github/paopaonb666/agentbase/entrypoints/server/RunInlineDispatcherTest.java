package io.github.paopaonb666.agentbase.entrypoints.server;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphBuilder;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.InMemoryCheckpointer;
import io.github.paopaonb666.agentbase.core.run.MemoryRunStore;
import io.github.paopaonb666.agentbase.core.run.NewRunRequest;
import io.github.paopaonb666.agentbase.core.run.RunInput;
import io.github.paopaonb666.agentbase.core.run.RunKind;
import io.github.paopaonb666.agentbase.core.run.RunRecord;
import io.github.paopaonb666.agentbase.core.run.RunService;
import io.github.paopaonb666.agentbase.core.run.RunStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** W4 inline 模式执行器：/v1/runs 创建的 run 在 app 进程内执行并消费 run_inputs 输入快照。 */
class RunInlineDispatcherTest {

    private Settings settings;
    private MemoryRunStore store;
    private RunService service;
    private InMemoryCheckpointer checkpointer;
    private AgentRuntime runtime;

    @BeforeEach
    void setUp() {
        settings = Settings.load(Map.of("ENV", "development"), null);
        store = new MemoryRunStore();
        service = new RunService(store, settings);
        checkpointer = new InMemoryCheckpointer();
        runtime = mock(AgentRuntime.class);
        when(runtime.settings()).thenReturn(settings);
        when(runtime.runStore()).thenReturn(store);
    }

    private RunRecord createRunWithInput(String threadId, String message) {
        NewRunRequest request = new NewRunRequest(null, "u1", "chat", "chat",
                "chat:" + threadId, RunKind.INVOKE, "chat", "main", null);
        return service.createRun(request, new RunInput(request.runId(), message, List.of(), null, false));
    }

    @Test
    void inlineExecuteConsumesPersistedInputAndFinalizesRun() {
        AtomicReference<GraphState> seen = new AtomicReference<>();
        CompiledGraph graph = GraphBuilder.begin()
                .addNode("chat", (state, ctx) -> {
                    seen.set(state);
                    ctx.emitDelta("reply");
                    return Map.of(GraphState.MESSAGES, List.of(AiMessage.from("reply")));
                })
                .entry("chat")
                .addEdge("chat", GraphBuilder.END)
                .compile(checkpointer, "chat");
        when(runtime.graph("chat")).thenReturn(graph);

        RunRecord created = createRunWithInput("t1", "你好");
        assertEquals(RunStatus.QUEUED, created.status());
        assertEquals("你好", store.findRunInput(created.runId()).orElseThrow().message());

        try (RunInlineDispatcher dispatcher = new RunInlineDispatcher(settings, runtime, store)) {
            dispatcher.execute(created.runId());
        }
        RunRecord done = store.findRun(created.runId()).orElseThrow();
        assertEquals(RunStatus.SUCCEEDED, done.status());
        assertEquals("done", done.outcome());
        assertNotNull(done.startedAt());
        assertNotNull(done.endedAt());
        assertNotNull(done.finalizedAt());
        GraphState state = checkpointer.get("chat:t1");
        assertNotNull(state);
        assertTrue(state.messages().stream().anyMatch(m -> m instanceof UserMessage u
                && u.singleText().equals("你好")));
        assertTrue(state.messages().stream().anyMatch(m -> m instanceof AiMessage a
                && a.text().equals("reply")));
        List<String> types = store.listEvents(created.runId(), 0, 100).stream()
                .map(io.github.paopaonb666.agentbase.core.run.RunEventRecord::eventType).toList();
        assertEquals("run", types.get(0));
        assertTrue(types.contains("done"));
        assertEquals(1, store.listOutboxEvents().size());
    }

    @Test
    void queueModeSubmitIsNoOpAndClaimedRunIsSkipped() {
        settings.run.executionMode = "queue";
        RunRecord created = createRunWithInput("t2", "hi");
        try (RunInlineDispatcher dispatcher = new RunInlineDispatcher(settings, runtime, store)) {
            assertEquals(false, dispatcher.enabled());
            dispatcher.submit(created.runId());
            dispatcher.execute(created.runId());
        }
        assertEquals(RunStatus.QUEUED, store.findRun(created.runId()).orElseThrow().status());

        settings.run.executionMode = "inline";
        RunRecord claimed = createRunWithInput("t3", "hi");
        service.claim(claimed.runId(), "other-worker");
        try (RunInlineDispatcher dispatcher = new RunInlineDispatcher(settings, runtime, store)) {
            assertEquals(true, dispatcher.enabled());
            dispatcher.submit("");
            dispatcher.execute(claimed.runId());
        }
        assertEquals(RunStatus.RUNNING, store.findRun(claimed.runId()).orElseThrow().status(),
                "已被其他 worker claim 的 run 不再执行");
    }
}
