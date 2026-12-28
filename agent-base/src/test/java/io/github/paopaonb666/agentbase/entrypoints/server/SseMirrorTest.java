package io.github.paopaonb666.agentbase.entrypoints.server;

import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphBuilder;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.InMemoryCheckpointer;
import io.github.paopaonb666.agentbase.core.graph.NodeContext;
import io.github.paopaonb666.agentbase.core.graph.RunConfig;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import io.github.paopaonb666.agentbase.extensions.redissvc.FakeRedisService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * SSE 镜像异步有序发布（perf B4）：无阻塞入队、单消费者保序、发布失败不中断、
 * 队列满丢弃计数、主流不等待慢 Redis。
 */
class SseMirrorTest {

    private static boolean await(java.util.function.BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return condition.getAsBoolean();
    }

    @Test
    void publishesInOrder() {
        List<String> published = new CopyOnWriteArrayList<>();
        FakeRedisService bus = new FakeRedisService() {
            @Override
            public long publish(String channel, String message) {
                published.add(message);
                return 1;
            }
        };
        SseStreams.SseMirror mirror = new SseStreams.SseMirror(bus, "sse:t1", 16);
        mirror.start();
        try {
            mirror.submit("a");
            mirror.submit("b");
            mirror.submit("c");
            assertTrue(await(() -> published.size() == 3));
            assertEquals(List.of("a", "b", "c"), published);
        } finally {
            mirror.stop();
        }
    }

    @Test
    void publishFailureDoesNotStopConsumer() {
        List<String> published = new CopyOnWriteArrayList<>();
        FakeRedisService bus = new FakeRedisService() {
            @Override
            public long publish(String channel, String message) {
                if ("bad".equals(message)) {
                    throw new IllegalStateException("redis down");
                }
                published.add(message);
                return 1;
            }
        };
        SseStreams.SseMirror mirror = new SseStreams.SseMirror(bus, "sse:t1", 16);
        mirror.start();
        try {
            mirror.submit("bad");
            mirror.submit("good");
            assertTrue(await(() -> published.equals(List.of("good"))));
        } finally {
            mirror.stop();
        }
    }

    @Test
    void fullQueueDropsAndCountsWithoutBlocking() {
        List<String> published = new CopyOnWriteArrayList<>();
        FakeRedisService bus = new FakeRedisService() {
            @Override
            public long publish(String channel, String message) {
                published.add(message);
                return 1;
            }
        };
        SseStreams.SseMirror mirror = new SseStreams.SseMirror(bus, "sse:t1", 2);
        mirror.submit("a");
        mirror.submit("b");
        mirror.submit("c");
        assertEquals(1, mirror.dropped());
        mirror.start();
        try {
            assertTrue(await(() -> published.size() == 2));
            assertEquals(List.of("a", "b"), published);
        } finally {
            mirror.stop();
        }
    }

    @Test
    void putAndMirrorDoesNotWaitForSlowPublish() throws Exception {
        List<String> published = new CopyOnWriteArrayList<>();
        FakeRedisService bus = new FakeRedisService() {
            @Override
            public long publish(String channel, String message) {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                published.add(message);
                return 1;
            }
        };
        SseStreams.SseMirror mirror = new SseStreams.SseMirror(bus, "sse:t1", 16);
        mirror.start();
        try {
            BlockingQueue<Object> queue = new ArrayBlockingQueue<>(16);
            AtomicBoolean cancelled = new AtomicBoolean(false);
            long start = System.nanoTime();
            SseStreams.putAndMirror(queue, new Events.DeltaEvent("x"), cancelled, mirror);
            long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
            assertTrue(elapsedMillis < 150, "主流不应等待 Redis 发布，实测 " + elapsedMillis + "ms");
            assertEquals(1, queue.size(), "本地队列仍收到事件");
            assertTrue(await(() -> published.size() == 1));
        } finally {
            mirror.stop();
        }
    }

    @Test
    void streamCompletesWithoutWaitingForSlowMirror() throws Exception {
        AgentModule.ModuleContext ctx = new AgentModule.ModuleContext(
                new Settings(), null, new InMemoryCheckpointer(), List.of(), null, null);
        CompiledGraph graph = GraphBuilder.begin()
                .addNode("n", (GraphState state, NodeContext nodeCtx) -> {
                    for (int i = 0; i < 4; i++) {
                        nodeCtx.emit(new Events.DeltaEvent("d" + i));
                    }
                    return Map.of();
                })
                .entry("n")
                .addEdge("n", GraphBuilder.END)
                .compile(ctx.checkpointer(), "chat");
        FakeRedisService bus = new FakeRedisService() {
            @Override
            public long publish(String channel, String message) {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return 1;
            }
        };
        SseEmitter emitter = Mockito.mock(SseEmitter.class);
        CountDownLatch completed = new CountDownLatch(1);
        doAnswer(inv -> {
            completed.countDown();
            return null;
        }).when(emitter).complete();
        long start = System.nanoTime();
        SseStreams.open(graph, List.of(new dev.langchain4j.data.message.UserMessage("hi")),
                Map.of(), new RunConfig("chat:sse-m", "u1", 25), "sse-m", null, null,
                emitter, bus);
        assertTrue(completed.await(3, TimeUnit.SECONDS));
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
        assertTrue(elapsedMillis < 900,
                "慢镜像不应拖住主流（内联发布需 >1200ms），实测 " + elapsedMillis + "ms");
    }
}
