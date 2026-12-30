package io.github.paopaonb666.agentbase.core.llm;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W5 T8：每个实际 provider 尝试计时/ok/tokens/fallbackIndex/errorKind（含失败与回退候选）。 */
class LlmCallObserverTest {

    private static final List<ChatMessage> MESSAGES = List.of(new UserMessage("hi"));

    private static LangChain4jRuntime runtime(ScriptedModels.ScriptedChatModel chat,
                                              ScriptedModels.ScriptedStreamingModel streaming,
                                              String model, String profile, LlmCallObserver observer) {
        return new LangChain4jRuntime(chat, streaming, model, false, 0, 0, 1.0, null,
                profile, observer);
    }

    @Test
    void invokeSuccessAndFailureBothReportDurationAndOk() {
        List<LlmCallEnd> ends = new ArrayList<>();
        ScriptedModels.ScriptedChatModel chat = new ScriptedModels.ScriptedChatModel(List.of(
                ScriptedModels.ScriptedResponse.of("ok", new TokenUsage(10, 5)),
                ScriptedModels.ScriptedResponse.failing(new IllegalStateException("boom"))));
        LangChain4jRuntime rt = runtime(chat, null, "m1", "fast", ends::add);
        assertEquals("ok", rt.invoke(MESSAGES).text());
        assertThrows(IllegalStateException.class, () -> rt.invoke(MESSAGES));
        assertEquals(2, ends.size());
        LlmCallEnd ok = ends.get(0);
        assertEquals("m1", ok.model());
        assertEquals("fast", ok.profile());
        assertEquals(10, ok.promptTokens());
        assertEquals(5, ok.completionTokens());
        assertTrue(ok.ok());
        assertEquals(0, ok.fallbackIndex());
        assertNull(ok.errorKind());
        assertTrue(ok.durationMs() >= 0);
        LlmCallEnd failed = ends.get(1);
        assertFalse(failed.ok());
        assertEquals(0, failed.promptTokens());
        assertEquals(0, failed.completionTokens());
        assertEquals("error", failed.errorKind());
        assertTrue(failed.durationMs() >= 0);
    }

    @Test
    void streamSuccessReportsTokensAndFailureReportsOkFalse() {
        List<LlmCallEnd> ends = new ArrayList<>();
        ScriptedModels.ScriptedStreamingModel streaming =
                new ScriptedModels.ScriptedStreamingModel(List.of(
                        ScriptedModels.ScriptedResponse.of("hello", new TokenUsage(7, 3)),
                        ScriptedModels.ScriptedResponse.failing(new IllegalStateException("stream broken"))));
        LangChain4jRuntime rt = runtime(new ScriptedModels.ScriptedChatModel(List.of()), streaming,
                "m2", "main", ends::add);
        List<String> deltas = new ArrayList<>();
        rt.stream(MESSAGES, List.of(), deltas::add);
        assertThrows(IllegalStateException.class,
                () -> rt.stream(MESSAGES, List.of(), deltas::add));
        assertEquals(2, ends.size());
        assertTrue(ends.get(0).ok());
        assertEquals(7, ends.get(0).promptTokens());
        assertEquals(3, ends.get(0).completionTokens());
        assertFalse(ends.get(1).ok());
        assertEquals("error", ends.get(1).errorKind());
        assertEquals(0, ends.get(1).promptTokens());
    }

    @Test
    void resilientRetriesAndFallbackCandidatesEachReportWithFallbackIndex() {
        List<LlmCallEnd> ends = new ArrayList<>();
        ScriptedModels.ScriptedChatModel primaryChat = new ScriptedModels.ScriptedChatModel(List.of(
                ScriptedModels.ScriptedResponse.failing(new IllegalStateException("primary-1")),
                ScriptedModels.ScriptedResponse.failing(new IllegalStateException("primary-2"))));
        ScriptedModels.ScriptedChatModel fallbackChat = new ScriptedModels.ScriptedChatModel(List.of(
                ScriptedModels.ScriptedResponse.of("backup", new TokenUsage(3, 4))));
        LangChain4jRuntime primary = runtime(primaryChat, null, "primary", "main", ends::add);
        LangChain4jRuntime fallback = runtime(fallbackChat, null, "backup-model", "main", ends::add);
        ResilientModelRuntime resilient = new ResilientModelRuntime(primary, List.of(fallback),
                1, 4, 0.0, 60.0, 20, ends::add);
        AiMessage msg = resilient.invoke(MESSAGES);
        assertEquals("backup", msg.text());
        assertEquals(3, ends.size());
        assertEquals(List.of(0, 0, 1), ends.stream().map(LlmCallEnd::fallbackIndex).toList());
        assertEquals(List.of(false, false, true), ends.stream().map(LlmCallEnd::ok).toList());
        assertEquals("primary", ends.get(0).model());
        assertEquals("backup-model", ends.get(2).model());
        assertEquals(3, ends.get(2).promptTokens());
        assertEquals(4, ends.get(2).completionTokens());
        assertTrue(ends.stream().allMatch(e -> e.durationMs() >= 0), "每次候选尝试都有耗时");
        assertNotNull(ends.get(0).errorKind());
        assertNotNull(ends.get(1).errorKind());
        assertNull(ends.get(2).errorKind());
    }

    @Test
    void resilientStreamFallbackReportsFallbackIndexAndTokens() {
        List<LlmCallEnd> ends = new ArrayList<>();
        ScriptedModels.ScriptedStreamingModel primaryStream =
                new ScriptedModels.ScriptedStreamingModel(List.of(
                        ScriptedModels.ScriptedResponse.failing(new IllegalStateException("primary stream down"))));
        ScriptedModels.ScriptedStreamingModel fallbackStream =
                new ScriptedModels.ScriptedStreamingModel(List.of(
                        ScriptedModels.ScriptedResponse.of("fallback text", new TokenUsage(2, 2))));
        LangChain4jRuntime primary = runtime(new ScriptedModels.ScriptedChatModel(List.of()),
                primaryStream, "p", "main", ends::add);
        LangChain4jRuntime fallback = runtime(new ScriptedModels.ScriptedChatModel(List.of()),
                fallbackStream, "f", "main", ends::add);
        ResilientModelRuntime resilient = new ResilientModelRuntime(primary, List.of(fallback),
                0, 4, 0.0, 60.0, 20, ends::add);
        List<String> deltas = new ArrayList<>();
        AiMessage msg = resilient.stream(MESSAGES, List.of(), deltas::add);
        assertEquals("fallback text", msg.text());
        assertEquals(List.of(0, 1), ends.stream().map(LlmCallEnd::fallbackIndex).toList());
        assertFalse(ends.get(0).ok());
        assertTrue(ends.get(1).ok());
        assertEquals(2, ends.get(1).promptTokens());
        assertEquals("fallback text", String.join("", deltas));
        assertTrue(ends.stream().allMatch(e -> e.durationMs() >= 0));
        assertNotNull(ends.get(0).errorKind());
        assertNull(ends.get(1).errorKind());
    }

    @Test
    void resilientWrapperReportsWhenDelegateIsNotLangChain4jRuntime() {
        List<LlmCallEnd> ends = new ArrayList<>();
        ModelRuntime fakePrimary = new ModelRuntime() {
            @Override
            public double tokenFactor() { return 1.0; }
            @Override
            public String profile() { return "main"; }
            @Override
            public int contextWindowTokens() { return 0; }
            @Override
            public boolean toolSafeStreaming() { return false; }
            @Override
            public ChatModel chat() { return null; }
            @Override
            public StreamingChatModel streaming() { return null; }
            @Override
            public AiMessage invoke(List<ChatMessage> messages) {
                throw new IllegalStateException("fake primary");
            }
            @Override
            public AiMessage stream(List<ChatMessage> messages, List<ToolSpecification> tools,
                                    Consumer<String> onDelta) {
                throw new IllegalStateException("fake primary");
            }
        };
        ModelRuntime fakeFallback = new ModelRuntime() {
            @Override
            public double tokenFactor() { return 1.0; }
            @Override
            public String profile() { return "main"; }
            @Override
            public int contextWindowTokens() { return 0; }
            @Override
            public boolean toolSafeStreaming() { return false; }
            @Override
            public ChatModel chat() { return null; }
            @Override
            public StreamingChatModel streaming() { return null; }
            @Override
            public AiMessage invoke(List<ChatMessage> messages) { return AiMessage.from("ok"); }
            @Override
            public AiMessage stream(List<ChatMessage> messages, List<ToolSpecification> tools,
                                    Consumer<String> onDelta) {
                onDelta.accept("ok");
                return AiMessage.from("ok");
            }
        };
        ResilientModelRuntime resilient = new ResilientModelRuntime(fakePrimary,
                List.of(fakeFallback), 0, 2, 0.0, 60.0, 20, ends::add);
        assertEquals("ok", resilient.invoke(MESSAGES).text());
        assertEquals(2, ends.size());
        assertFalse(ends.get(0).ok());
        assertEquals(0, ends.get(0).fallbackIndex());
        assertNotNull(ends.get(0).errorKind());
        assertTrue(ends.get(1).ok());
        assertEquals(1, ends.get(1).fallbackIndex());
        assertEquals("main", ends.get(1).profile());
    }

    @Test
    void stalledStreamReportsStreamStalledDurationAndOkFalse() {
        List<LlmCallEnd> ends = new ArrayList<>();
        StreamingChatModel silent = new StreamingChatModel() {
            @Override
            public void doChat(dev.langchain4j.model.chat.request.ChatRequest request,
                               dev.langchain4j.model.chat.response.StreamingChatResponseHandler handler) {
                // 半开连接：既不返回 delta 也不结束/报错。
            }

            @Override
            public dev.langchain4j.model.chat.request.ChatRequestParameters defaultRequestParameters() {
                return dev.langchain4j.model.chat.request.ChatRequestParameters.builder().build();
            }

            @Override
            public List<dev.langchain4j.model.chat.listener.ChatModelListener> listeners() {
                return List.of();
            }

            @Override
            public dev.langchain4j.model.ModelProvider provider() {
                return dev.langchain4j.model.ModelProvider.OTHER;
            }

            @Override
            public java.util.Set<dev.langchain4j.model.chat.Capability> supportedCapabilities() {
                return java.util.Set.of();
            }
        };
        LangChain4jRuntime rt = new LangChain4jRuntime(
                new ScriptedModels.ScriptedChatModel(List.of()), silent, "stalled", false, 0,
                100, 1.0, null, "main", ends::add);
        assertThrows(LangChain4jRuntime.StreamStalledException.class,
                () -> rt.stream(MESSAGES, List.of(), token -> { }));
        assertEquals(1, ends.size());
        LlmCallEnd end = ends.get(0);
        assertFalse(end.ok());
        assertEquals("stream_stalled", end.errorKind());
        assertEquals("stalled", end.model());
        assertTrue(end.durationMs() >= 80, "实际耗时：" + end.durationMs());
        assertEquals(0, end.promptTokens());
        assertEquals(0, end.completionTokens());
    }

    @Test
    void cancelledStreamReportsInterruptedDurationAndOkFalse() throws Exception {
        List<LlmCallEnd> ends = Collections.synchronizedList(new ArrayList<>());
        StreamingChatModel silent = new StreamingChatModel() {
            @Override
            public void doChat(dev.langchain4j.model.chat.request.ChatRequest request,
                               dev.langchain4j.model.chat.response.StreamingChatResponseHandler handler) {
                // 阻塞等待，由外部取消（interrupt）打断。
            }

            @Override
            public dev.langchain4j.model.chat.request.ChatRequestParameters defaultRequestParameters() {
                return dev.langchain4j.model.chat.request.ChatRequestParameters.builder().build();
            }

            @Override
            public List<dev.langchain4j.model.chat.listener.ChatModelListener> listeners() {
                return List.of();
            }

            @Override
            public dev.langchain4j.model.ModelProvider provider() {
                return dev.langchain4j.model.ModelProvider.OTHER;
            }

            @Override
            public java.util.Set<dev.langchain4j.model.chat.Capability> supportedCapabilities() {
                return java.util.Set.of();
            }
        };
        LangChain4jRuntime rt = new LangChain4jRuntime(
                new ScriptedModels.ScriptedChatModel(List.of()), silent, "cancelled", false, 0,
                0, 1.0, null, "main", ends::add);
        java.util.concurrent.atomic.AtomicReference<Throwable> thrown =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                rt.stream(MESSAGES, List.of(), token -> { });
            } catch (Throwable t) {
                thrown.set(t);
            }
        }, "llm-cancel-test");
        worker.start();
        Thread.sleep(120);
        worker.interrupt();
        worker.join(5_000);
        assertFalse(worker.isAlive());
        assertNotNull(thrown.get());
        assertEquals(1, ends.size());
        LlmCallEnd end = ends.get(0);
        assertFalse(end.ok());
        assertEquals("interrupted", end.errorKind());
        assertTrue(end.durationMs() >= 80, "取消前已耗时：" + end.durationMs());
    }

}
