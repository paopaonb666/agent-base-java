package io.github.paopaonb666.agentbase.core.run;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphBuilder;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.InMemoryCheckpointer;
import io.github.paopaonb666.agentbase.core.llm.CircuitBreakedModelRuntime;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** T14：steer 跨进程（API 实例 A 写入，worker 实例 B 执行）节点边界注入恰一次且重试不重不漏。 */
class RunSteerCrossProcessTest {

    private static long steerMessageCount(GraphState state, String text) {
        return state.messages().stream().filter(m -> m instanceof UserMessage u
                && text.equals(u.singleText())).count();
    }

    @Test
    void apiInstanceSteerIsInjectedAtNextWorkerNodeBoundaryOnce() throws Exception {
        Settings settings = Settings.load(Map.of("ENV", "development"), null);
        MemoryRunStore store = new MemoryRunStore();
        RunService workerService = new RunService(store, settings);
        RunService apiService = new RunService(store, settings);
        RunExecutor executor = new RunExecutor(store, workerService, settings);
        InMemoryCheckpointer checkpointer = new InMemoryCheckpointer();
        CountDownLatch nodeAEntered = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        AtomicInteger sawInB = new AtomicInteger();
        CompiledGraph graph = GraphBuilder.begin()
                .addNode("a", (state, ctx) -> {
                    nodeAEntered.countDown();
                    try {
                        assertTrue(releaseA.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return Map.of(GraphState.MESSAGES, List.of(AiMessage.from("a done")));
                })
                .addNode("b", (state, ctx) -> {
                    if (steerMessageCount(state, "跨进程插话") == 1) {
                        sawInB.incrementAndGet();
                    }
                    return Map.of(GraphState.MESSAGES, List.of(AiMessage.from("b done")));
                })
                .entry("a")
                .addEdge("a", "b")
                .addEdge("b", GraphBuilder.END)
                .compile(checkpointer, "chat");

        RunRecord created = workerService.createRun(NewRunRequest.of(
                "u1", "chat", "chat", "chat:t14"));
        RunClaim claim = workerService.claim(created.runId(), "worker-b");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<RunRecord> running = pool.submit(() -> executor.execute(claim, graph,
                    new GraphState(List.of(UserMessage.from("hi")), Map.of()), 25, null));
            assertTrue(nodeAEntered.await(5, TimeUnit.SECONDS));
            RunSteer steer = apiService.steer(created.runId(), "u1", "跨进程插话");
            assertEquals("user", steer.kind());
            releaseA.countDown();
            RunRecord done = running.get(10, TimeUnit.SECONDS);
            assertEquals(RunStatus.SUCCEEDED, done.status());
            assertEquals(1, sawInB.get(), "steer 在下一节点边界注入一次");
            assertTrue(store.listPendingSteers(created.runId(), 10).isEmpty());
            GraphState finalState = checkpointer.get("chat:t14");
            assertEquals(1, steerMessageCount(finalState, "跨进程插话"));
            List<RunEventRecord> events = store.listEvents(created.runId(), 0, 200);
            assertEquals(1, events.stream().filter(e -> e.eventType().equals("step")
                    && e.eventJson().contains("\"name\":\"steer\"")).count());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void steerConsumedBeforeRetryIsNotInjectedTwice() {
        Settings settings = Settings.load(Map.of("ENV", "development"), null);
        settings.run.maxAttempts = 3;
        MemoryRunStore store = new MemoryRunStore();
        RunService service = new RunService(store, settings);
        RunExecutor executor = new RunExecutor(store, service, settings);
        InMemoryCheckpointer checkpointer = new InMemoryCheckpointer();
        AtomicInteger attempts = new AtomicInteger();
        AtomicInteger retrySawCount = new AtomicInteger(-1);
        CompiledGraph graph = GraphBuilder.begin()
                .addNode("chat", (state, ctx) -> {
                    int attempt = attempts.incrementAndGet();
                    if (attempt == 1) {
                        throw new CircuitBreakedModelRuntime.CircuitOpenException("stream down", 1L);
                    }
                    retrySawCount.set((int) steerMessageCount(state, "只注入一次"));
                    return Map.of(GraphState.MESSAGES, List.of(AiMessage.from("ok")));
                })
                .entry("chat")
                .addEdge("chat", GraphBuilder.END)
                .compile(checkpointer, "chat");
        RunRecord created = service.createRun(NewRunRequest.of(
                "u1", "chat", "chat", "chat:t14-retry"));
        RunClaim first = service.claim(created.runId(), "w1");
        service.steer(created.runId(), "u1", "只注入一次");
        RunRecord retry = executor.execute(first, graph,
                new GraphState(List.of(UserMessage.from("hi")), Map.of()), 25, null);
        assertEquals(RunStatus.QUEUED, retry.status());
        RunClaim second = service.claim(created.runId(), "w2");
        RunRecord done = executor.execute(second, graph, new GraphState(), 25, null);
        assertEquals(RunStatus.SUCCEEDED, done.status());
        assertEquals(1, retrySawCount.get(), "重试读取已持久化的 steer 消息，不重复注入");
        GraphState finalState = checkpointer.get("chat:t14-retry");
        assertEquals(1, steerMessageCount(finalState, "只注入一次"));
        assertTrue(store.listPendingSteers(created.runId(), 10).isEmpty());
        List<RunEventRecord> events = store.listEvents(created.runId(), 0, 200);
        assertEquals(1, events.stream().filter(e -> e.eventType().equals("step")
                && e.eventJson().contains("\"name\":\"steer\"")).count());
    }
}
