package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.graph.EventSink;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W2 RunEventCollector：live tap 逐条、连续 delta 合并、非 delta 封段、step 去重。 */
class RunEventCollectorTest {

    @Test
    void consecutiveDeltasMergeAtFirstPositionAndKeepRelativeToolOrder() {
        List<Object> live = new ArrayList<>();
        RunEventCollector collector = new RunEventCollector(live::add);
        collector.accept(Events.StepEvent.running("chat"));
        collector.accept(new Events.DeltaEvent("先"));
        collector.accept(new Events.DeltaEvent("说"));
        collector.accept(new Events.ToolCallEvent("c1", "calc", "start", Map.of(), null, null, null, null));
        collector.accept(new Events.ToolCallEvent("c1", "calc", "end", Map.of(), "1", "ok", 5, null));
        collector.accept(new Events.DeltaEvent("总"));
        collector.accept(new Events.DeltaEvent("结"));
        collector.accept(Events.StepEvent.completed("chat"));

        assertEquals(8, live.size(), "live tap 收到未合并的原始事件");
        List<Object> merged = collector.drainEvents();
        assertEquals(6, merged.size());
        assertEquals(Events.StepEvent.running("chat"), merged.get(0));
        assertEquals(new Events.DeltaEvent("先说"), merged.get(1));
        assertTrue(merged.get(2) instanceof Events.ToolCallEvent);
        assertTrue(merged.get(3) instanceof Events.ToolCallEvent);
        assertEquals(new Events.DeltaEvent("总结"), merged.get(4));
        assertEquals(Events.StepEvent.completed("chat"), merged.get(5));
        assertTrue(collector.isEmpty());
    }

    @Test
    void duplicateStepStatusIsDedupedAndDrainDraftsUsesEventTypes() {
        RunEventCollector collector = new RunEventCollector(null);
        collector.accept(Events.StepEvent.running("a"));
        collector.accept(Events.StepEvent.running("a"));
        collector.accept(Events.StepEvent.completed("a"));
        collector.accept(Events.StepEvent.completed("a"));
        collector.accept(new Events.DeltaEvent("x"));
        List<RunEventDraft> drafts = collector.drainDrafts();
        assertEquals(3, drafts.size());
        assertEquals("step", drafts.get(0).eventType());
        assertEquals("step", drafts.get(1).eventType());
        assertEquals("delta", drafts.get(2).eventType());
        assertTrue(drafts.get(2).eventJson().contains("\"content\":\"x\""));
    }

    @Test
    void liveOnlyDoesNotEnterCommitBufferAndCancellationDelegates() {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        List<Object> live = new ArrayList<>();
        RunEventCollector collector = new RunEventCollector(live::add, cancelled::get);
        collector.liveOnly(new Events.PingEvent());
        assertEquals(1, live.size());
        assertTrue(collector.isEmpty());
        assertFalse(collector.cancelled());
        cancelled.set(true);
        assertTrue(collector.cancelled());
    }

    @Test
    void emptyDrainReturnsImmutableEmpty() {
        RunEventCollector collector = new RunEventCollector((EventSink) null);
        assertTrue(collector.drainDrafts().isEmpty());
    }
}
