package io.github.paopaonb666.agentbase.core.run;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.context.ContextEngine;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.InMemoryCheckpointer;
import io.github.paopaonb666.agentbase.core.llm.CircuitBreakedModelRuntime;
import io.github.paopaonb666.agentbase.core.llm.ModelRuntime;
import io.github.paopaonb666.agentbase.extensions.collab.SupervisorGraphs;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import io.github.paopaonb666.agentbase.modules.chat.ChatModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** T7：handoff 子图不污染外层 run（字段/事件/失败重放清子图 Thread 后重建）。 */
class RunHandoffIsolationTest {

    private static final class ScriptedModel implements ModelRuntime {
        private final Deque<Object> script = new ArrayDeque<>();

        ScriptedModel(Object... responses) {
            for (Object response : responses) {
                script.add(response);
            }
        }

        private AiMessage next() {
            Object next = script.poll();
            if (next instanceof RuntimeException e) {
                throw e;
            }
            if (next == null) {
                throw new IllegalStateException("scripted responses exhausted");
            }
            return (AiMessage) next;
        }

        @Override
        public ChatModel chat() {
            return new ChatModel() {
                @Override
                public ChatResponse doChat(ChatRequest request) {
                    return ChatResponse.builder().aiMessage(next()).build();
                }
            };
        }

        @Override
        public StreamingChatModel streaming() {
            return null;
        }

        @Override
        public AiMessage stream(List<ChatMessage> messages, List<ToolSpecification> tools,
                                Consumer<String> onDelta) {
            AiMessage reply = next();
            String text = reply.text() == null ? "" : reply.text();
            for (int i = 0; i < text.length(); i += 4) {
                onDelta.accept(text.substring(i, Math.min(text.length(), i + 4)));
            }
            return reply;
        }

        @Override
        public AiMessage invoke(List<ChatMessage> messages) {
            return next();
        }
    }

    private static AiMessage handoff(String target, String callId) {
        return new AiMessage("", List.of(ToolExecutionRequest.builder()
                .id(callId)
                .name(SupervisorGraphs.HANDOFF_TOOL_PREFIX + target)
                .arguments("{}")
                .build()));
    }

    private Settings settings;
    private MemoryRunStore store;
    private RunService service;
    private RunExecutor executor;
    private InMemoryCheckpointer checkpointer;

    @BeforeEach
    void setUp() {
        settings = Settings.load(Map.of("ENV", "development"), null);
        store = new MemoryRunStore();
        service = new RunService(store, settings);
        executor = new RunExecutor(store, service, settings);
        checkpointer = new InMemoryCheckpointer();
    }

    private CompiledGraph supervisorGraph(ModelRuntime model) {
        AgentModule.ModuleContext ctx = new AgentModule.ModuleContext(
                settings, model, checkpointer, List.of(), null, null);
        return SupervisorGraphs.buildSupervisorGraph(ctx, Map.of("chat", new ChatModule()));
    }

    private static GraphState userInput(String text) {
        return new GraphState(List.of(UserMessage.from(text)), Map.of());
    }

    private static boolean containsText(List<ChatMessage> messages, String needle) {
        return messages.stream().anyMatch(m -> {
            String text = ContextEngine.contentText(m);
            return text != null && text.contains(needle);
        });
    }

    @Test
    void normalHandoffKeepsOuterRunFieldsAndForwardsSubgraphEvents() {
        ScriptedModel model = new ScriptedModel(
                handoff("chat", "h1"),
                AiMessage.from("draft answer"),
                AiMessage.from("final answer"));
        CompiledGraph graph = supervisorGraph(model);
        RunRecord created = service.createRun(NewRunRequest.of(
                "u1", "supervisor", "supervisor", "supervisor:t7"));
        RunClaim claim = service.claim(created.runId(), "w1");
        List<Object> liveEvents = new ArrayList<>();
        RunRecord done = executor.execute(claim, graph, userInput("帮我写一段"),
                25, liveEvents::add);

        assertEquals(RunStatus.SUCCEEDED, done.status());
        assertEquals("done", done.outcome());
        assertEquals(1, done.attempt(), "子图执行不改外层 attempt");
        assertNotNull(done.startedAt());
        assertNotNull(done.endedAt());
        assertEquals(1, store.listRunsByUser("u1", null, null, null, 10).size(),
                "子图不产生额外 runs 行");
        boolean subgraphStep = liveEvents.stream().anyMatch(e -> e instanceof Events.StepEvent s
                && "agent".equals(s.name()));
        assertTrue(subgraphStep, "子图节点事件进入外层事件流");
        assertTrue(liveEvents.stream().anyMatch(e -> e instanceof Events.DeltaEvent));
        List<RunEventRecord> persisted = store.listEvents(created.runId(), 0, 200);
        assertTrue(persisted.stream().anyMatch(e -> e.eventType().equals("step")
                && e.eventJson().contains("\"name\":\"agent\"")));
        assertTrue(persisted.stream().anyMatch(e -> e.eventType().equals("delta")));
        assertTrue(containsText(checkpointer.get("supervisor:t7").messages(), "final answer"));
        assertTrue(containsText(checkpointer.get("supervisor:t7@chat").messages(), "draft answer"),
                "子图快照落在派生 threadId 下");
    }

    @Test
    void failedHandoffReplaysNodeAfterClearingStaleSubgraphThread() {
        ScriptedModel model = new ScriptedModel(
                handoff("chat", "h1"),
                new CircuitBreakedModelRuntime.CircuitOpenException("llm down", 1L),
                AiMessage.from("fresh draft"),
                AiMessage.from("recovered final"));
        CompiledGraph graph = supervisorGraph(model);
        RunRecord created = service.createRun(NewRunRequest.of(
                "u1", "supervisor", "supervisor", "supervisor:t7b"));
        RunClaim first = service.claim(created.runId(), "w1");
        RunRecord retry = executor.execute(first, graph, userInput("hi"), 25, null);
        assertEquals(RunStatus.QUEUED, retry.status(), "llm_unavailable 可重试回到 queued");
        assertEquals(1, retry.attempt());
        assertNotNull(retry.startedAt());
        java.time.Instant firstStartedAt = retry.startedAt();

        checkpointer.put("supervisor:t7b@chat", new GraphState(
                List.of(UserMessage.from("STALE-SUBGRAPH-MARKER")), Map.of()));
        RunClaim second = service.claim(created.runId(), "w2");
        assertNotNull(second);
        assertEquals(2, second.run().attempt());
        RunRecord done = executor.execute(second, graph, new GraphState(), 25, null);

        assertEquals(RunStatus.SUCCEEDED, done.status());
        assertEquals(2, done.attempt());
        assertEquals(firstStartedAt, done.startedAt(), "重试不改外层 started_at");
        assertEquals(1, store.listRunsByUser("u1", null, null, null, 10).size());
        GraphState sub = checkpointer.get("supervisor:t7b@chat");
        assertTrue(containsText(sub.messages(), "fresh draft"));
        assertTrue(!containsText(sub.messages(), "STALE-SUBGRAPH-MARKER"),
                "重放 handoff 前必须清掉子图旧 Thread 后重建");
        GraphState outer = checkpointer.get("supervisor:t7b");
        assertTrue(containsText(outer.messages(), "recovered final"));
        List<RunEventRecord> events = store.listEvents(created.runId(), 0, 200);
        assertTrue(events.stream().anyMatch(e -> e.eventType().equals("step")
                && e.eventJson().contains("\"name\":\"agent\"")));
        assertNull(outer.extra().get("pending_approval"));
    }
}
