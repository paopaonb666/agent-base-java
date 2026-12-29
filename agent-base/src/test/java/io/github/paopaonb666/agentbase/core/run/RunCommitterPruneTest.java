package io.github.paopaonb666.agentbase.core.run;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphBuilder;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.InMemoryCheckpointer;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W4 §4.1：RunCommitter 在提交事务内按 RUN_EVENTS_PRUNE_KEEP 裁剪并推进水位。 */
class RunCommitterPruneTest {

    @Test
    void commitPrunesOldestEventsAndAdvancesWatermark() {
        Settings settings = Settings.load(Map.of("ENV", "development"), null);
        settings.run.eventsPruneKeep = 3;
        MemoryRunStore store = new MemoryRunStore();
        RunService service = new RunService(store, settings);
        RunExecutor executor = new RunExecutor(store, service, settings);
        CompiledGraph graph = GraphBuilder.begin()
                .addNode("chat", (state, ctx) -> {
                    for (int i = 0; i < 5; i++) {
                        ctx.emit(new Events.ToolCallEvent("call-" + i, "tool", "start",
                                Map.of("i", i), null, null, null, null));
                    }
                    return Map.of(GraphState.MESSAGES, List.of(AiMessage.from("ok")));
                })
                .entry("chat")
                .addEdge("chat", GraphBuilder.END)
                .compile(new InMemoryCheckpointer(), "chat");
        RunRecord created = service.createRun(NewRunRequest.of("u1", "chat", "chat", "chat:t1"));
        RunClaim claim = service.claim(created.runId(), "w1");
        RunRecord done = executor.execute(claim, graph,
                new GraphState(List.of(UserMessage.from("hi")), Map.of()), 25, null);
        assertEquals(RunStatus.SUCCEEDED, done.status());
        assertTrue(done.lastSeq() > 3, "应产生超过 keep 的事件：" + done.lastSeq());
        assertEquals(done.lastSeq() - 3, done.eventsPrunedBeforeSeq(),
                "水位应推进到被删最大 seq（keep=3）");
        List<RunEventRecord> remaining = store.listEvents(done.runId(), 0, 100);
        assertEquals(3, remaining.size());
        assertEquals(done.eventsPrunedBeforeSeq() + 1, remaining.get(0).seq());
        assertEquals("done", remaining.get(remaining.size() - 1).eventType());
        // 旧 after_seq 位于水位以下 → 路由层 410 语义的判定依据
        assertTrue(done.eventsPrunedBeforeSeq() > 0);
    }
}
