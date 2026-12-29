package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.GraphStateJson;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W2 游标信封：归属只看 run_id、JSON 往返、非法结构容错。 */
class RunCursorTest {

    @Test
    void ownershipIgnoresAttemptAndLeaseEpoch() {
        RunCursor cursor = new RunCursor(1, "run-1", 2, 7, "tools", true);
        assertTrue(cursor.ownedBy("run-1"));
        assertFalse(cursor.ownedBy("run-2"));
        assertEquals(2, cursor.attempt());
        assertEquals(7, cursor.leaseEpoch());
    }

    @Test
    void writeReadRoundTripAndJsonRoundTripPreserveBusinessExtras() {
        GraphState state = new GraphState();
        state.extra().put("attachments", List.of("a.png"));
        state.extra().put("plan", Map.of("seed", 1));
        RunCursor.write(state, new RunCursor(1, "run-9", 1, 3, "__end__", true));
        assertEquals(new RunCursor(1, "run-9", 1, 3, "__end__", true), RunCursor.read(state));

        GraphState parsed = GraphStateJson.fromJson(GraphStateJson.toJson(state));
        assertEquals(new RunCursor(1, "run-9", 1, 3, "__end__", true), RunCursor.read(parsed));
        assertEquals(List.of("a.png"), parsed.extra().get("attachments"));
        assertEquals(Map.of("seed", 1), parsed.extra().get("plan"));
    }

    @Test
    void clearAndMalformedCursor() {
        GraphState state = new GraphState();
        state.extra().put(RunCursor.EXTRA_KEY, Map.of("next", ""));
        assertNull(RunCursor.read(state));
        RunCursor.write(state, new RunCursor(1, "r", 1, 1, "n", true));
        assertTrue(RunCursor.present(state));
        RunCursor.clear(state);
        assertFalse(RunCursor.present(state));
        assertNull(RunCursor.read(state));
        assertNull(RunCursor.read(null));
    }

    @Test
    void validationRejectsMissingRunIdOrNext() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new RunCursor(1, "", 1, 1, "n", true));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new RunCursor(1, "r", 1, 1, "", true));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new RunCursor(0, "r", 1, 1, "n", true));
    }
}
