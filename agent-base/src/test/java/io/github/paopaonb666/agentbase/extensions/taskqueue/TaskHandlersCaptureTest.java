package io.github.paopaonb666.agentbase.extensions.taskqueue;

import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.llm.UsageContext;
import io.github.paopaonb666.agentbase.core.run.RunKind;
import io.github.paopaonb666.agentbase.core.run.RunRecord;
import io.github.paopaonb666.agentbase.core.run.RunStatus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** W5 T18：Finalizer 的 memory_capture 派发复用 TaskHandlers.memoryCapture（队列/本地两路）。 */
class TaskHandlersCaptureTest {

    private static RunRecord run() {
        return RunRecord.builder().runId("run-1").userId("u1").module("chat")
                .graphModule("chat").threadId("chat:t1").kind(RunKind.INVOKE)
                .status(RunStatus.SUCCEEDED).build();
    }

    private static AgentRuntime runtime(AgentModule.MemoryServicePort memory,
                                        TaskQueue taskQueue, CompiledGraph graph) {
        AgentRuntime runtime = mock(AgentRuntime.class);
        Settings settings = Settings.load(Map.of("ENV", "development"), null);
        when(runtime.memory()).thenReturn(memory);
        when(runtime.taskQueue()).thenReturn(taskQueue);
        when(runtime.settings()).thenReturn(settings);
        when(runtime.graph("chat")).thenReturn(graph);
        return runtime;
    }

    private static CompiledGraph graphWithMessage() {
        CompiledGraph graph = mock(CompiledGraph.class);
        when(graph.getState(any())).thenReturn(new GraphState(
                List.of(UserMessage.from("hello")), Map.of()));
        return graph;
    }

    @Test
    void dispatchCapturePublishesTaskQueueWithIdempotencyKeyWhenSupported() {
        AgentModule.MemoryServicePort memory = mock(AgentModule.MemoryServicePort.class);
        when(memory.captureReady()).thenReturn(true);
        TaskQueue taskQueue = mock(TaskQueue.class);
        when(taskQueue.supports("memory_capture")).thenReturn(true);
        when(taskQueue.publish(eq("memory_capture"), anyMap(), anyMap())).thenReturn("msg-1");
        CompiledGraph graph = graphWithMessage();
        AgentRuntime runtime = runtime(memory, taskQueue, graph);
        TaskHandlers.dispatchCapture(runtime, run());
        @SuppressWarnings("unchecked")
        var payloadCaptor = org.mockito.ArgumentCaptor.forClass(Map.class);
        @SuppressWarnings("unchecked")
        var headerCaptor = org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(taskQueue).publish(eq("memory_capture"), payloadCaptor.capture(), headerCaptor.capture());
        Map<?, ?> payload = (Map<?, ?>) payloadCaptor.getValue();
        assertEquals("u1", payload.get("user_id"));
        assertEquals("chat", payload.get("agent_id"));
        assertEquals("chat:t1", payload.get("thread_id"));
        assertEquals("run-1", payload.get("run_id"));
        assertEquals("capture:run-1", ((Map<?, ?>) headerCaptor.getValue()).get("idempotency_key"));
        verify(memory, never()).captureTurn(anyString(), anyString(), anyString(), anyList(),
                anyBoolean(), anyInt());
    }

    @Test
    void dispatchCaptureRunsLocalHandlerUnderMemoryCaptureAttribution() {
        AgentModule.MemoryServicePort memory = mock(AgentModule.MemoryServicePort.class);
        when(memory.captureReady()).thenReturn(true);
        AtomicReference<UsageContext.Attribution> seen = new AtomicReference<>();
        when(memory.captureTurn(anyString(), anyString(), anyString(), anyList(), anyBoolean(),
                anyInt())).thenAnswer(inv -> {
            seen.set(UsageContext.current());
            return Map.of();
        });
        AgentRuntime runtime = runtime(memory, null, graphWithMessage());
        TaskHandlers.dispatchCapture(runtime, run());
        UsageContext.Attribution attr = seen.get();
        assertNotNull(attr, "本地 memoryCapture 应绑定 UsageContext");
        assertEquals("memory_capture", attr.source());
        assertEquals("u1", attr.userId());
        assertEquals("chat", attr.module());
        assertEquals("chat:t1", attr.threadId());
        assertNull(attr.runId());
        assertNull(attr.runSink());
        assertNull(UsageContext.current(), "调用后恢复线程上下文");
        assertTrue(true);
    }

    @Test
    void dispatchCaptureNoOpsWhenMemoryNotReady() {
        AgentModule.MemoryServicePort memory = mock(AgentModule.MemoryServicePort.class);
        when(memory.captureReady()).thenReturn(false);
        TaskQueue taskQueue = mock(TaskQueue.class);
        AgentRuntime runtime = runtime(memory, taskQueue, graphWithMessage());
        TaskHandlers.dispatchCapture(runtime, run());
        verify(taskQueue, never()).publish(anyString(), anyMap(), anyMap());
        verify(memory, never()).captureTurn(anyString(), anyString(), anyString(), anyList(),
                anyBoolean(), anyInt());
    }
}
