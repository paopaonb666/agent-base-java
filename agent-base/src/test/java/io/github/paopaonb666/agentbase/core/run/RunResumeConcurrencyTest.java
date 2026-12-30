package io.github.paopaonb666.agentbase.core.run;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphBuilder;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.InMemoryCheckpointer;
import io.github.paopaonb666.agentbase.core.graph.PauseForApprovalException;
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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** T5：并发两次 POST resume 同一 paused run —— 恰一个成功一个 409，工具不重复执行。 */
class RunResumeConcurrencyTest {

    @Test
    void concurrentResumeCreatesExactlyOneNewRunAndExecutesToolOnce() throws Exception {
        Settings settings = Settings.load(Map.of("ENV", "development"), null);
        MemoryRunStore store = new MemoryRunStore();
        RunService service = new RunService(store, settings);
        RunExecutor executor = new RunExecutor(store, service, settings);
        InMemoryCheckpointer checkpointer = new InMemoryCheckpointer();
        AtomicInteger toolCalls = new AtomicInteger();
        CompiledGraph graph = GraphBuilder.begin()
                .addNode("gate", (state, ctx) -> {
                    throw new PauseForApprovalException("tools", "需要审批");
                })
                .addNode("tools", (state, ctx) -> {
                    toolCalls.incrementAndGet();
                    return Map.of(GraphState.MESSAGES, List.of(AiMessage.from("tool done")));
                })
                .entry("gate")
                .addEdge("gate", "tools")
                .addEdge("tools", GraphBuilder.END)
                .compile(checkpointer, "chat");

        RunRecord created = service.createRun(NewRunRequest.of("u1", "chat", "chat", "chat:t5"));
        RunClaim claim = service.claim(created.runId(), "w1");
        RunRecord paused = executor.execute(claim, graph,
                new GraphState(List.of(UserMessage.from("run tool")), Map.of()), 25, null);
        assertEquals(RunStatus.PAUSED, paused.status());
        assertEquals(0, toolCalls.get());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        try {
            Future<Object> f1 = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                try {
                    return service.resume(paused.runId(), "u1");
                } catch (RuntimeException e) {
                    return e;
                }
            });
            Future<Object> f2 = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                try {
                    return service.resume(paused.runId(), "u1");
                } catch (RuntimeException e) {
                    return e;
                }
            });
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            Object r1 = f1.get(10, TimeUnit.SECONDS);
            Object r2 = f2.get(10, TimeUnit.SECONDS);
            Object success = r1 instanceof ResumeResult ? r1 : r2;
            Object failure = r1 instanceof ResumeResult ? r2 : r1;
            assertInstanceOf(ResumeResult.class, success);
            assertInstanceOf(RunConflictException.class, failure);
            ResumeResult resumed = (ResumeResult) success;
            assertTrue(resumed.createdNewRun());
            assertEquals(RunStatus.RESUMED, store.findRun(paused.runId()).orElseThrow().status());
            String newRunId = resumed.run().runId();
            assertEquals(newRunId,
                    store.findRun(paused.runId()).orElseThrow().consumedByRunId());
            assertEquals(paused.runId(), store.findRun(newRunId).orElseThrow().resumeOf());
            assertEquals(1, store.listRunsByThread("chat:t5").stream()
                    .filter(r -> r.kind() == RunKind.RESUME).count(), "resume_of 唯一");
            assertEquals(2, store.listRunsByThread("chat:t5").size());

            RunClaim resumedClaim = service.claim(newRunId, "w2");
            assertNotNull(resumedClaim);
            RunRecord finished = executor.execute(resumedClaim, graph, new GraphState(), 25, null);
            assertEquals(RunStatus.SUCCEEDED, finished.status());
            assertEquals(1, toolCalls.get(), "并发 resume 不重复执行工具");
        } finally {
            pool.shutdownNow();
        }
    }
}
