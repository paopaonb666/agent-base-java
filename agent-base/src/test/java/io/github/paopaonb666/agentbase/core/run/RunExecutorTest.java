package io.github.paopaonb666.agentbase.core.run;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphBuilder;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.InMemoryCheckpointer;
import io.github.paopaonb666.agentbase.core.graph.PauseForApprovalException;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W2 T0/T18：新 Run 引擎多轮游标、审批恢复、游标节点删除、取消、steer、计量原子落库。 */
class RunExecutorTest {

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

    private RunClaim createAndClaim(String userId, String threadId, String owner) {
        RunRecord run = service.createRun(NewRunRequest.of(userId, "chat", "chat", threadId));
        return service.claim(run.runId(), owner);
    }

    private static GraphState userInput(String text) {
        return new GraphState(List.of(UserMessage.from(text)), Map.of());
    }

    private static List<String> eventTypes(List<RunEventRecord> events) {
        return events.stream().map(RunEventRecord::eventType).toList();
    }

    @Test
    void multiTurnInvokeCommitsCursorDeltaAndUsageEachRound() {
        AtomicInteger calls = new AtomicInteger();
        CompiledGraph graph = GraphBuilder.begin()
                .addNode("chat", (state, ctx) -> {
                    int n = calls.incrementAndGet();
                    ctx.emitDelta("回");
                    ctx.emitDelta("答" + n);
                    ctx.runContext().ledger().record(UsageRecordDraft.run(
                            ctx.runContext().runId(), "u1", "chat", "chat:t1",
                            "main", "mock", 10, 5, 20, true, 0, null));
                    return Map.of(GraphState.MESSAGES, List.of(AiMessage.from("reply-" + n)));
                })
                .entry("chat")
                .addEdge("chat", GraphBuilder.END)
                .compile(checkpointer, "chat");

        RunClaim first = createAndClaim("u1", "chat:t1", "w1");
        RunRecord done1 = executor.execute(first, graph, userInput("hi-1"), 25, null);
        assertEquals(RunStatus.SUCCEEDED, done1.status());
        assertEquals("done", done1.outcome());
        assertEquals(10, done1.promptTokens());
        assertEquals(5, done1.completionTokens());
        assertEquals(1, done1.llmCalls());
        GraphState state1 = checkpointer.get("chat:t1");
        assertEquals(first.run().runId(), RunCursor.read(state1).runId());
        List<RunEventRecord> events1 = store.listEvents(first.run().runId(), 0, 100);
        assertEquals("run", events1.get(0).eventType());
        assertTrue(eventTypes(events1).contains("delta"));
        assertTrue(eventTypes(events1).contains("done"));
        assertEquals(done1.lastSeq(), events1.size());

        RunClaim second = createAndClaim("u1", "chat:t1", "w2");
        RunRecord done2 = executor.execute(second, graph, userInput("hi-2"), 25, null);
        assertEquals(RunStatus.SUCCEEDED, done2.status());
        GraphState state2 = checkpointer.get("chat:t1");
        assertEquals(second.run().runId(), RunCursor.read(state2).runId());
        assertEquals(4, state2.messages().size(), "两轮 user+ai 消息都保留（D 分支 apply input）");
        List<RunEventRecord> events2 = store.listEvents(second.run().runId(), 0, 100);
        assertEquals("run", events2.get(0).eventType());
        assertEquals(1, events2.stream().filter(e -> e.eventType().equals("delta")).count());
        assertEquals(1, done2.llmCalls());
    }

    @Test
    void pausedResumeStartsFromResumeNodeAndRewritesCursorOwner() {
        CompiledGraph graph = GraphBuilder.begin()
                .addNode("chat", (state, ctx) -> {
                    throw new PauseForApprovalException("tools", "need approval");
                })
                .addNode("tools", (state, ctx) -> {
                    ctx.emitDelta("approved");
                    return Map.of(GraphState.MESSAGES, List.of(AiMessage.from("tool done")));
                })
                .entry("chat")
                .addEdge("chat", "tools")
                .addEdge("tools", GraphBuilder.END)
                .compile(checkpointer, "chat");

        RunClaim claim = createAndClaim("u1", "chat:t1", "w1");
        RunRecord paused = executor.execute(claim, graph, userInput("run tool"), 25, null);
        assertEquals(RunStatus.PAUSED, paused.status());
        assertEquals("paused", paused.outcome());
        assertNull(paused.endedAt());
        GraphState pausedState = checkpointer.get("chat:t1");
        assertEquals("tools", RunCursor.read(pausedState).next());
        assertTrue(pausedState.extra().containsKey("pending_approval"));

        ResumeResult resumed = service.resume(paused.runId());
        assertTrue(resumed.createdNewRun());
        assertEquals(RunStatus.RESUMED, resumed.source().status());
        assertNotNull(resumed.source().endedAt());
        RunClaim resumedClaim = service.claim(resumed.run().runId(), "w2");
        RunRecord finished = executor.execute(resumedClaim, graph, new GraphState(), 25, null);
        assertEquals(RunStatus.SUCCEEDED, finished.status());
        List<RunEventRecord> events = store.listEvents(resumed.run().runId(), 0, 100);
        assertEquals("run", events.get(0).eventType());
        assertEquals("step", events.get(1).eventType());
        assertTrue(events.get(1).eventJson().contains("\"name\":\"tools\""),
                "resume 新 run 首个 step 必须是 resume_node 而非入口");
        GraphState finalState = checkpointer.get("chat:t1");
        assertEquals(resumed.run().runId(), RunCursor.read(finalState).runId());
        assertFalse(finalState.extra().containsKey("pending_approval"));
    }

    @Test
    void cursorNodeRemovedFailsWithSpecificErrorCode() {
        CompiledGraph graph = GraphBuilder.begin()
                .addNode("chat", (state, ctx) -> Map.of())
                .entry("chat")
                .addEdge("chat", GraphBuilder.END)
                .compile(checkpointer, "chat");
        RunClaim claim = createAndClaim("u1", "chat:t1", "w1");
        GraphState stale = new GraphState();
        RunCursor.write(stale, new RunCursor(1, claim.run().runId(), 1, 1, "deleted-node", true));
        checkpointer.put("chat:t1", stale);

        RunRecord failed = executor.execute(claim, graph, new GraphState(), 25, null);
        assertEquals(RunStatus.FAILED, failed.status());
        assertEquals(RunErrorCode.CURSOR_NODE_REMOVED.wire(), failed.errorCode());
        assertEquals("cursor_node_removed", failed.outcome());
        assertNotNull(failed.endedAt());
        assertTrue(eventTypes(store.listEvents(claim.run().runId(), 0, 100)).contains("error"));
    }

    @Test
    void dbCancelAtNodeBoundaryStopsBeforeNextNodeAndCommitsCancelled() {
        AtomicInteger secondCalls = new AtomicInteger();
        String[] runId = new String[1];
        CompiledGraph graph = GraphBuilder.begin()
                .addNode("first", (state, ctx) -> {
                    service.cancel(runId[0]);
                    return Map.of(GraphState.MESSAGES, List.of(AiMessage.from("half")));
                })
                .addNode("second", (state, ctx) -> {
                    secondCalls.incrementAndGet();
                    return Map.of();
                })
                .entry("first")
                .addEdge("first", "second")
                .addEdge("second", GraphBuilder.END)
                .compile(checkpointer, "chat");
        RunClaim claim = createAndClaim("u1", "chat:t1", "w1");
        runId[0] = claim.run().runId();
        RunRecord result = executor.execute(claim, graph, userInput("go"), 25, null);
        assertEquals(RunStatus.CANCELLED, result.status());
        assertEquals("cancelled", result.outcome());
        assertNotNull(result.endedAt());
        assertEquals(0, secondCalls.get());
        assertNull(RunCursor.read(checkpointer.get("chat:t1")), "取消提交清 cursor");
    }

    @Test
    void steerIsInjectedAtNodeBoundaryAndMarkedConsumed() {
        AtomicInteger sawSteer = new AtomicInteger();
        CompiledGraph graph = GraphBuilder.begin()
                .addNode("chat", (state, ctx) -> {
                    if (state.messages().stream().anyMatch(m -> m instanceof UserMessage u
                            && u.singleText().contains("steer!"))) {
                        sawSteer.incrementAndGet();
                    }
                    ctx.emitDelta("ok");
                    return Map.of(GraphState.MESSAGES, List.of(AiMessage.from("steered")));
                })
                .entry("chat")
                .addEdge("chat", GraphBuilder.END)
                .compile(checkpointer, "chat");
        RunClaim claim = createAndClaim("u1", "chat:t1", "w1");
        service.steer(claim.run().runId(), "u1", "steer!");
        RunRecord done = executor.execute(claim, graph, userInput("hi"), 25, null);
        assertEquals(RunStatus.SUCCEEDED, done.status());
        assertEquals(1, sawSteer.get());
        assertTrue(store.listPendingSteers(claim.run().runId(), 10).isEmpty());
        List<RunEventRecord> events = store.listEvents(claim.run().runId(), 0, 100);
        assertTrue(events.stream().anyMatch(e -> e.eventType().equals("step")
                && e.eventJson().contains("\"name\":\"steer\"")));
    }

    @Test
    void finishWithLedgerAccumulatesSummaryAcrossAttemptsAndPersistsAttemptColumn() {
        settings.run.maxAttempts = 2;
        RunRecord run = service.createRun(NewRunRequest.of("u1", "chat", "chat", "chat:t1"));
        RunClaim first = service.claim(run.runId(), "w1");
        UsageLedger ledger1 = new UsageLedger();
        ledger1.record(UsageRecordDraft.run(run.runId(), "u1", "chat", "chat:t1",
                "main", "mock-a", 10, 5, 100, true, 0, null));
        RunRecord retry = service.finish(first.lease(), Events.RunTermination.FAILED,
                null, "first failure", ledger1);
        assertEquals(RunStatus.QUEUED, retry.status());
        assertEquals(10, retry.promptTokens());
        assertEquals(5, retry.completionTokens());
        assertEquals(1, retry.llmCalls());
        ledger1.clear();

        RunClaim second = service.claim(run.runId(), "w2");
        UsageLedger ledger2 = new UsageLedger();
        ledger2.record(UsageRecordDraft.run(run.runId(), "u1", "chat", "chat:t1",
                "main", "mock-b", 3, 2, 50, false, 1, "timeout"));
        RunRecord failed = service.finish(second.lease(), Events.RunTermination.FAILED,
                null, "second failure", ledger2);
        assertEquals(RunStatus.FAILED, failed.status());
        assertEquals(13, failed.promptTokens());
        assertEquals(7, failed.completionTokens());
        assertEquals(2, failed.llmCalls());
        List<UsageRecord> rows = store.listUsageByRun(run.runId());
        assertEquals(2, rows.size());
        assertEquals(1, rows.get(0).attempt());
        assertEquals(2, rows.get(1).attempt());
        assertFalse(rows.get(1).ok());
        assertEquals("timeout", rows.get(1).errorKind());
        assertEquals(1, rows.get(1).fallbackIndex());
        List<RunEventRecord> events = store.listEvents(run.runId(), 0, 100);
        assertTrue(eventTypes(events).contains("error"));
        assertTrue(eventTypes(events).contains("done"));
    }
}
