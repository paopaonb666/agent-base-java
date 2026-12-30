package io.github.paopaonb666.agentbase.core.run;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphBuilder;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.InMemoryCheckpointer;
import io.github.paopaonb666.agentbase.core.storage.MemoryCoreStore;
import io.github.paopaonb666.agentbase.core.storage.MessageNodeRecord;
import io.github.paopaonb666.agentbase.core.storage.tree.TreeNodes;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Finalizer 树尾回写接线：按 run.turnNodeId 幂等追加 AI 尾巴。 */
class RunTreeTailsTest {

    @Test
    void writerAppendsTailToTreeFromGraphSnapshot() {
        Settings settings = Settings.load(Map.of("ENV", "development"), null);
        MemoryCoreStore core = new MemoryCoreStore();
        InMemoryCheckpointer cp = new InMemoryCheckpointer();
        CompiledGraph graph = GraphBuilder.begin()
                .addNode("chat", (state, ctx) -> Map.of())
                .entry("chat")
                .addEdge("chat", GraphBuilder.END)
                .compile(cp, "chat");
        AgentRuntime runtime = mock(AgentRuntime.class);
        when(runtime.threadIndex()).thenReturn(core);
        when(runtime.graph("chat")).thenReturn(graph);
        when(runtime.redis()).thenReturn(null);
        core.claimThreadIndex(io.github.paopaonb666.agentbase.core.storage.ThreadIndexRecord
                .create("chat:t", "u1", "chat", "hi"));
        MessageNodeRecord human = TreeNodes.fromChatMessage(
                UserMessage.from("hi"), "chat:t", null, 1);
        core.appendNode(human);
        core.setCurrentNode("chat:t", human.nodeId());
        cp.put("chat:t", new GraphState(List.of(
                UserMessage.from("hi"), AiMessage.from("reply")), Map.of()));

        MemoryRunStore store = new MemoryRunStore();
        RunService service = new RunService(store, settings);
        RunRecord run = service.createRun(new NewRunRequest(null, "u1", "chat", "chat",
                "chat:t", RunKind.INVOKE, "chat", "main", human.nodeId()));
        RunFinalizer.TreeTailWriter writer = RunTreeTails.writer(runtime, settings);
        writer.accept(run);

        List<MessageNodeRecord> nodes = core.listNodes("chat:t", false);
        assertEquals(2, nodes.size());
        MessageNodeRecord ai = nodes.get(1);
        assertEquals("ai", ai.role());
        assertEquals("reply", ai.content());
        assertEquals(human.nodeId(), ai.parentId());
        assertEquals(ai.nodeId(), core.getCurrentNode("chat:t"));

        writer.accept(run);
        assertEquals(2, core.listNodes("chat:t", false).size(), "幂等重放不重复追加");
    }

    @Test
    void writerNoOpsWhenRuntimeOrTreeStoreAbsent() {
        assertNull(RunTreeTails.writer(null, new Settings()));
        AgentRuntime runtime = mock(AgentRuntime.class);
        when(runtime.threadIndex()).thenReturn(null);
        Settings settings = Settings.load(Map.of("ENV", "development"), null);
        MemoryRunStore store = new MemoryRunStore();
        RunRecord run = new RunService(store, settings).createRun(NewRunRequest.of(
                "u1", "chat", "chat", "chat:none"));
        RunTreeTails.writer(runtime, settings).accept(run);
        when(runtime.graph("chat")).thenReturn(null);
        RunTreeTails.writer(runtime, null).accept(run);
    }
}
