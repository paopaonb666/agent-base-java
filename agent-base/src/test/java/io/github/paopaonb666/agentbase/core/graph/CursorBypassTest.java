package io.github.paopaonb666.agentbase.core.graph;

import io.github.paopaonb666.agentbase.core.run.RunCursor;
import io.github.paopaonb666.agentbase.core.storage.tree.TreeService;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W2 v3 §2.3：树物化与压缩写回两条旁路都必须清 __run_cursor。 */
class CursorBypassTest {

    @Test
    void materializeBranchRemovesRunCursorButKeepsOtherExtras() {
        InMemoryCheckpointer cp = new InMemoryCheckpointer();
        CompiledGraph graph = GraphBuilder.singleNode("chat", (s, ctx) -> Map.of(), cp);
        GraphState state = new GraphState();
        RunCursor.write(state, new RunCursor(1, "run-1", 1, 1, "chat", true));
        state.extra().put("attachments", List.of("a"));
        cp.put("chat:t1", state);

        TreeService.materializeBranch(null, graph, RunConfig.of("chat:t1", "u1"),
                "chat:t1", List.of());

        GraphState after = cp.get("chat:t1");
        assertFalse(RunCursor.present(after));
        assertEquals(List.of("a"), after.extra().get("attachments"));
    }

    @Test
    void compactionExtraRemovesRunCursorAndKeepsBusinessExtras() {
        Map<String, Object> prior = new LinkedHashMap<>();
        prior.put(RunCursor.EXTRA_KEY, new RunCursor(1, "run-1", 1, 1, "chat", true).toMap());
        prior.put("attachments", List.of("a"));
        Map<String, Object> extra = CompactionService.compactionExtra(prior, 10, 100, 2);
        assertFalse(extra.containsKey(RunCursor.EXTRA_KEY));
        assertEquals(List.of("a"), extra.get("attachments"));
        assertTrue(extra.containsKey("compaction"));
    }
}
