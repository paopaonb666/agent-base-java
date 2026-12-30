package io.github.paopaonb666.agentbase.entrypoints.worker;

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
import io.github.paopaonb666.agentbase.core.run.RunCursor;
import io.github.paopaonb666.agentbase.core.run.RunExecutor;
import io.github.paopaonb666.agentbase.core.run.RunHealth;
import io.github.paopaonb666.agentbase.core.run.RunRecord;
import io.github.paopaonb666.agentbase.core.run.RunService;
import io.github.paopaonb666.agentbase.core.run.RunStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W3 RunWorker：claim 唤醒、drain 优雅让出 attempt-1 + 新 dispatch_seq、从 cursor 续跑。 */
class RunWorkerTest {

    private Settings settings;
    private MemoryRunStore store;
    private RunService service;
    private RunExecutor executor;
    private InMemoryCheckpointer checkpointer;
    private AgentRuntime runtime;

    @BeforeEach
    void setUp() {
        RunHealth.reset();
        settings = Settings.load(Map.of("ENV", "development"), null);
        store = new MemoryRunStore();
        service = new RunService(store, settings);
        executor = new RunExecutor(store, service, settings);
        checkpointer = new InMemoryCheckpointer();
        runtime = Mockito.mock(AgentRuntime.class);
        Mockito.when(runtime.settings()).thenReturn(settings);
    }

    @AfterEach
    void tearDown() {
        RunHealth.reset();
    }

    private static GraphState userInput(String text) {
        return new GraphState(List.of(UserMessage.from(text)), Map.of());
    }

    @Test
    void drainYieldsInFlightRunWithAttemptUnchangedAndNewWorkerResumesFromCursor() throws Exception {
        AtomicInteger node1Calls = new AtomicInteger();
        AtomicInteger node2Calls = new AtomicInteger();
        AtomicBoolean blockNode2 = new AtomicBoolean(true);
        CountDownLatch inNode2 = new CountDownLatch(1);
        CompiledGraph graph = GraphBuilder.begin()
                .addNode("first", (state, ctx) -> {
                    node1Calls.incrementAndGet();
                    return Map.of(GraphState.MESSAGES, List.of(AiMessage.from("first done")));
                })
                .addNode("second", (state, ctx) -> {
                    if (blockNode2.get()) {
                        inNode2.countDown();
                        try {
                            Thread.sleep(30_000);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("interrupted during long tool");
                        }
                    }
                    node2Calls.incrementAndGet();
                    ctx.emitDelta("resumed");
                    return Map.of(GraphState.MESSAGES, List.of(AiMessage.from("second done")));
                })
                .entry("first")
                .addEdge("first", "second")
                .addEdge("second", GraphBuilder.END)
                .compile(checkpointer, "chat");
        Mockito.when(runtime.graph("chat")).thenReturn(graph);

        RunRecord run = service.createRun(NewRunRequest.of("u1", "chat", "chat", "chat:t1"));
        String runId = run.runId();
        RunWorker workerA = new RunWorker(settings, runtime, service, executor,
                r -> userInput("hi"), "worker-A");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> resultA = pool.submit(() -> workerA.handleRun(runId));
            assertTrue(inNode2.await(10, TimeUnit.SECONDS), "worker A 已执行完 first 并停在 second");
            RunRecord mid = store.findRun(runId).orElseThrow();
            assertEquals(RunStatus.RUNNING, mid.status());
            assertEquals("second", RunCursor.read(checkpointer.get("chat:t1")).next());
            assertEquals(1, node1Calls.get());
            assertEquals(0, node2Calls.get());

            int yielded = workerA.drainAndStop(1);
            assertEquals(1, yielded);
            assertFalse(resultA.get(10, TimeUnit.SECONDS), "旧 worker 被租约 fencing 拒绝 finish");
            RunRecord afterDrain = store.findRun(runId).orElseThrow();
            assertEquals(RunStatus.QUEUED, afterDrain.status());
            assertEquals(0, afterDrain.attempt(), "优雅让出 attempt 净不变（claim 后 1 → 让出 -1）");
            assertEquals(2, afterDrain.dispatchSeq());
            assertNotNull(afterDrain.queuedAt());
            assertEquals(null, afterDrain.leaseOwner());
            assertTrue(store.listOutboxEvents().stream().anyMatch(e ->
                    e.eventId().equals(io.github.paopaonb666.agentbase.core.run.RunDispatch
                            .eventId(runId, 2))));
        } finally {
            pool.shutdownNow();
        }

        blockNode2.set(false);
        RunWorker workerB = new RunWorker(settings, runtime, service, executor,
                r -> new GraphState(), "worker-B");
        assertTrue(workerB.handleRun(runId), "新 worker claim 成功并续跑");
        RunRecord done = store.findRun(runId).orElseThrow();
        assertEquals(RunStatus.SUCCEEDED, done.status());
        assertEquals("done", done.outcome());
        assertEquals(1, done.attempt());
        assertEquals(2, done.leaseEpoch());
        assertEquals(1, node1Calls.get(), "从 cursor.next=second 续跑，first 不重跑");
        assertEquals(1, node2Calls.get());
        assertTrue(store.listEvents(runId, 0, 100).stream()
                .anyMatch(e -> e.eventJson().contains("resumed")));
        assertFalse(workerB.handleRun("missing"), "claim 0 行返回 false");
    }

    @Test
    void handleRunWithNoClaimReturnsFalseAndDoesNotExecute() {
        CompiledGraph graph = GraphBuilder.begin()
                .addNode("chat", (state, ctx) -> Map.of())
                .entry("chat")
                .addEdge("chat", GraphBuilder.END)
                .compile(checkpointer, "chat");
        Mockito.when(runtime.graph("chat")).thenReturn(graph);
        RunWorker worker = new RunWorker(settings, runtime, service, executor,
                r -> new GraphState(), "worker-1");
        assertFalse(worker.handleRun("no-such-run"));
        assertEquals(0, worker.activeCount());
        assertEquals(0, worker.drainAndStop(1));
    }
}
