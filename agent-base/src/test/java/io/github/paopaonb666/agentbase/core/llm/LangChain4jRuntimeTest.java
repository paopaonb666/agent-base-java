package io.github.paopaonb666.agentbase.core.llm;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.output.TokenUsage;
import io.github.paopaonb666.agentbase.core.context.ContextEngine;
import io.github.paopaonb666.agentbase.core.text.EstimatingTokenCounter;
import io.github.paopaonb666.agentbase.extensions.Metrics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link LangChain4jRuntime} 的流式/回退/usage 语义测试：
 *
 * <ul>
 *   <li>流式：逐 delta 聚合出完整文本，最终 AiMessage 用累计文本显式重造
 *       （对应 Python _stream_and_accumulate 的显式 AIMessage 构造）。</li>
 *   <li>tool-safe 快档：绑工具退非流式（对应 _ToolSafeStreamChatOpenAI），
 *       纯聊天仍流式。</li>
 *   <li>usage 钩子：每次调用结束投递 (model, usage)。</li>
 *   <li>usage 观测：invoke / 原生流式 / 非流式回退三条真实调用路径都投递
 *       usageSink；{@link UsageSinks#llmMetricsSink} 把 usage 转投
 *       {@link Metrics#llm()}（llm_tokens_total / llm_calls_total）。</li>
 * </ul>
 */
class LangChain4jRuntimeTest {

    private static final List<ChatMessage> MESSAGES = List.of(new UserMessage("hi"));

    private static ToolSpecification echoTool() {
        return ToolSpecification.builder()
                .name("echo")
                .description("原样回显输入")
                .build();
    }

    private static ToolExecutionRequest echoCall() {
        return ToolExecutionRequest.builder()
                .id("call1")
                .name("echo")
                .arguments("{\"text\":\"hi\"}")
                .build();
    }

    private static final class DeltaCapture implements Consumer<String> {
        final List<String> deltas = new ArrayList<>();

        @Override
        public void accept(String token) {
            deltas.add(token);
        }

        String joined() {
            return String.join("", deltas);
        }
    }

    @Test
    void streamCollectsDeltasAndRebuildsAiMessage() {
        ScriptedModels.ScriptedStreamingModel streaming =
                new ScriptedModels.ScriptedStreamingModel(List.of(ScriptedModels.ScriptedResponse.of("hello world")));
        LangChain4jRuntime runtime = new LangChain4jRuntime(
                new ScriptedModels.ScriptedChatModel(List.of()), streaming, "scripted-main", false, null);
        DeltaCapture capture = new DeltaCapture();
        AiMessage result = runtime.stream(MESSAGES, List.of(), capture);
        // "hello world"（11 字符）按 4 字符切片 → 3 段 delta。
        assertEquals(List.of("hell", "o wo", "rld"), capture.deltas);
        assertEquals("hello world", capture.joined());
        // 显式重造：内容一致但不是 onCompleteResponse 原样透传的那个实例。
        assertEquals("hello world", result.text());
    }

    @Test
    void rebuiltAiMessageCarriesStableAuditId() {
        // #123：每次模型调用产出的 AiMessage 带唯一稳定 id（审计/前端锚点）；
        // 两次调用 id 不同；invoke 路径同口径。
        ScriptedModels.ScriptedStreamingModel streaming =
                new ScriptedModels.ScriptedStreamingModel(List.of(
                        ScriptedModels.ScriptedResponse.of("a"),
                        ScriptedModels.ScriptedResponse.of("a")));
        LangChain4jRuntime runtime = new LangChain4jRuntime(
                new ScriptedModels.ScriptedChatModel(List.of()), streaming, "scripted-main", false, null);
        AiMessage first = runtime.stream(MESSAGES, List.of(), delta -> {});
        AiMessage second = runtime.stream(MESSAGES, List.of(), delta -> {});
        assertTrue(first.attribute("id", String.class) != null
                        && first.attribute("id", String.class).startsWith("msg-"),
                "重建消息应带 msg- 前缀的稳定 id");
        assertEquals("a", first.text());
        assertTrue(!first.attribute("id", String.class)
                .equals(second.attribute("id", String.class)), "不同调用 id 唯一");
        ScriptedModels.ScriptedChatModel chat =
                new ScriptedModels.ScriptedChatModel(List.of(ScriptedModels.ScriptedResponse.of("b")));
        LangChain4jRuntime plain = new LangChain4jRuntime(chat, null, "scripted-main", false, null);
        AiMessage invoked = plain.invoke(MESSAGES);
        assertTrue(invoked.attribute("id", String.class) != null, "invoke 路径同口径");
    }

    @Test
    void streamNativePreservesAggregatedAttributesAndThinking() {
        // R2-F6：流式重造不再丢弃聚合产物的 attributes / thinking——invoke/
        // fallback 路径本就保留，三条路径对称；文本仍以回调累计为权威。
        AiMessage aggregated = AiMessage.builder()
                .text("聚合文本")
                .thinking("思考链")
                .attributes(java.util.Map.of("provider_key", "pv"))
                .build();
        ScriptedModels.ScriptedStreamingModel streaming =
                new ScriptedModels.ScriptedStreamingModel(List.of(
                        ScriptedModels.ScriptedResponse.of(aggregated)));
        LangChain4jRuntime runtime = new LangChain4jRuntime(
                new ScriptedModels.ScriptedChatModel(List.of()), streaming, "scripted-main", false, null);
        DeltaCapture capture = new DeltaCapture();
        AiMessage result = runtime.stream(MESSAGES, List.of(), capture);

        assertEquals("聚合文本", result.text(), "文本 = 回调累计（与聚合产物一致）");
        assertEquals("思考链", result.thinking(), "thinking 随重造保留");
        assertEquals("pv", result.attribute("provider_key", String.class),
                "provider attributes 穿透（修复前被丢弃）");
        assertTrue(result.attribute("id", String.class) != null,
                "withAuditMetadata 的稳定 id 照常追加");
    }

    @Test
    void stalledStreamFailsFastWithIdleWatchdog() {
        // #74：provider 半途停止发 delta 且不结束——idle 看门狗让它快速
        // 失败（StreamStalledException），不再等 600s HTTP 总超时。
        dev.langchain4j.model.chat.StreamingChatModel stalling =
                new dev.langchain4j.model.chat.StreamingChatModel() {
                    @Override
                    public void chat(dev.langchain4j.model.chat.request.ChatRequest request,
                                     dev.langchain4j.model.chat.response.StreamingChatResponseHandler handler) {
                        handler.onPartialResponse("半截");
                        // 既不 onComplete 也不 onError：模拟静默断流。
                    }
                };
        LangChain4jRuntime runtime = new LangChain4jRuntime(
                new ScriptedModels.ScriptedChatModel(List.of()), stalling, "scripted-main",
                false, 0, 200, null);
        long start = System.nanoTime();
        LangChain4jRuntime.StreamStalledException error = assertThrows(
                LangChain4jRuntime.StreamStalledException.class,
                () -> runtime.stream(MESSAGES, List.of(), delta -> {}));
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
        assertTrue(elapsedMillis < 5_000, "idle 看门狗应快速失败，实测 " + elapsedMillis + "ms");
        assertTrue(error.getMessage().contains("idle"), error.getMessage());
    }

    @Test
    void lateDeltasAfterStreamAbortAreDropped() throws Exception {
        // A-3（审查 P2-3）：idle 超时上抛后 provider 恢复发流——迟到的
        // onPartialResponse 不得 append / fire onDelta（会与重试流交错、把
        // Resilient 的 deltaEmitted 置真污染判型）。idle=50ms：上抛发生在
        // ~100-150ms；"late" 在 300ms 才发（aborted 已置位）——修复前它会
        // 漏进 onDelta 列表（实测红），出口前的 "first" 是合法 delta 不受影响。
        java.util.concurrent.atomic.AtomicReference<
                dev.langchain4j.model.chat.response.StreamingChatResponseHandler> handlerRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.CountDownLatch lateFired = new java.util.concurrent.CountDownLatch(1);
        dev.langchain4j.model.chat.StreamingChatModel lateResuming =
                new dev.langchain4j.model.chat.StreamingChatModel() {
                    @Override
                    public void chat(dev.langchain4j.model.chat.request.ChatRequest request,
                                     dev.langchain4j.model.chat.response.StreamingChatResponseHandler handler) {
                        handlerRef.set(handler);
                        handler.onPartialResponse("first");
                        // 停顿后恢复：等看门狗上抛之后再发 delta。
                        Thread sender = new Thread(() -> {
                            try {
                                Thread.sleep(300);
                            } catch (InterruptedException ignored) {
                                return;
                            }
                            handler.onPartialResponse("late");
                            lateFired.countDown();
                        }, "late-delta-sender");
                        sender.setDaemon(true);
                        sender.start();
                    }
                };
        LangChain4jRuntime runtime = new LangChain4jRuntime(
                new ScriptedModels.ScriptedChatModel(List.of()), lateResuming, "scripted-main",
                false, 0, 50, null);
        DeltaCapture capture = new DeltaCapture();
        assertThrows(LangChain4jRuntime.StreamStalledException.class,
                () -> runtime.stream(MESSAGES, List.of(), capture));
        assertTrue(lateFired.await(2, java.util.concurrent.TimeUnit.SECONDS),
                "迟到 delta 应已发出（时序前提）");
        assertEquals(List.of("first"), capture.deltas,
                "出口后的迟到 delta 整体丢弃——只保留出口前的合法 delta");
    }

    @Test
    void streamAggregatesToolCallsWithAccumulatedText() {
        ScriptedModels.ScriptedResponse scripted = ScriptedModels.ScriptedResponse.withToolCalls(
                " I will use the tool. ", List.of(echoCall()));
        ScriptedModels.ScriptedStreamingModel streaming =
                new ScriptedModels.ScriptedStreamingModel(List.of(scripted));
        LangChain4jRuntime runtime = new LangChain4jRuntime(
                new ScriptedModels.ScriptedChatModel(List.of()), streaming, "scripted-main", false, null);
        AiMessage result = runtime.stream(MESSAGES, List.of(echoTool()), new DeltaCapture());
        assertEquals(" I will use the tool. ", result.text());
        assertTrue(result.hasToolExecutionRequests());
        assertEquals("echo", result.toolExecutionRequests().get(0).name());
        assertEquals("{\"text\":\"hi\"}", result.toolExecutionRequests().get(0).arguments());
    }

    @Test
    void streamDeliversUsageToSink() {
        TokenUsage usage = new TokenUsage(11, 7);
        ScriptedModels.ScriptedStreamingModel streaming =
                new ScriptedModels.ScriptedStreamingModel(List.of(ScriptedModels.ScriptedResponse.of("hey", usage)));
        List<String> models = new ArrayList<>();
        List<TokenUsage> usages = new ArrayList<>();
        LangChain4jRuntime runtime = new LangChain4jRuntime(
                new ScriptedModels.ScriptedChatModel(List.of()), streaming, "scripted-main", false,
                (model, u) -> {
                    models.add(model);
                    usages.add(u);
                });
        runtime.stream(MESSAGES, List.of(), new DeltaCapture());
        assertEquals(List.of("scripted-main"), models);
        assertEquals(1, usages.size());
        assertSame(usage, usages.get(0), "原样转投 onCompleteResponse 携带的 usage");
    }

    @Test
    void invokeDeliversUsageToSink() {
        TokenUsage usage = new TokenUsage(3, 5);
        ScriptedModels.ScriptedChatModel chat =
                new ScriptedModels.ScriptedChatModel(List.of(ScriptedModels.ScriptedResponse.of("hi", usage)));
        LangChain4jRuntime runtime = new LangChain4jRuntime(chat, null, "scripted-main", false,
                (model, u) -> {
                    assertEquals("scripted-main", model);
                    assertSame(usage, u);
                });
        assertEquals("hi", runtime.invoke(MESSAGES).text());
    }

    @Test
    void toolSafeFastWithToolsFallsBackToNonStream() {
        // 快档 + 绑工具 → 走非流式（消费 chat 脚本，流式脚本不动）；
        // 整段文本作为单个 onDelta（对应 _ToolSafeStreamChatOpenAI 的整体 yield）。
        ScriptedModels.ScriptedRuntime fast = ScriptedModels.ScriptedRuntime.fast(
                List.of(ScriptedModels.ScriptedResponse.withToolCalls("", List.of(echoCall()))));
        DeltaCapture capture = new DeltaCapture();
        AiMessage result = fast.stream(MESSAGES, List.of(echoTool()), capture);
        assertEquals("", result.text());
        assertTrue(result.hasToolExecutionRequests());
        assertEquals(0, capture.deltas.size(), "空文本没有可流式内容，不回调 delta");
        assertEquals(1, fast.chatModel.received().size(), "非流式视图被消费");
        assertEquals(0, fast.streamingModel.received().size(), "流式视图未被触碰");
    }

    @Test
    void toolSafeFastWithToolsDeliversWholeTextAsSingleDelta() {
        ScriptedModels.ScriptedRuntime fast = ScriptedModels.ScriptedRuntime.fast(
                List.of(ScriptedModels.ScriptedResponse.of("whole answer")));
        DeltaCapture capture = new DeltaCapture();
        fast.stream(MESSAGES, List.of(echoTool()), capture);
        assertEquals(List.of("whole answer"), capture.deltas, "整段一次回调，不逐 token");
        assertEquals(0, fast.streamingModel.received().size());
    }

    @Test
    void toolSafeFastWithoutToolsStaysStreaming() {
        // 快档纯聊天（不绑工具）仍走流式，SSE delta 体验不变。
        ScriptedModels.ScriptedRuntime fast = ScriptedModels.ScriptedRuntime.fast(
                List.of(ScriptedModels.ScriptedResponse.of("hello world")));
        DeltaCapture capture = new DeltaCapture();
        AiMessage result = fast.stream(MESSAGES, List.of(), capture);
        assertEquals(List.of("hell", "o wo", "rld"), capture.deltas, "不绑工具时逐 token 流式");
        assertEquals("hello world", result.text());
        assertEquals(1, fast.streamingModel.received().size(), "流式视图被消费");
        assertEquals(0, fast.chatModel.received().size(), "非流式视图未被触碰");
    }

    @Test
    void mainProfileWithToolsStaysStreaming() {
        // 主档没有工具安全开关：绑工具也原生流式（行为零变化）。
        ScriptedModels.ScriptedRuntime main = ScriptedModels.ScriptedRuntime.main(
                List.of(ScriptedModels.ScriptedResponse.of("hello world")));
        DeltaCapture capture = new DeltaCapture();
        main.stream(MESSAGES, List.of(echoTool()), capture);
        assertEquals(3, capture.deltas.size());
        assertEquals(1, main.streamingModel.received().size());
    }

    @Test
    void missingStreamingModelFallsBackToNonStream() {
        // streaming() 为 null（未配置流式）：stream 全走非流式。
        ScriptedModels.ScriptedChatModel chat =
                new ScriptedModels.ScriptedChatModel(List.of(ScriptedModels.ScriptedResponse.of("fallback text")));
        LangChain4jRuntime runtime = new LangChain4jRuntime(chat, null, "scripted-main", false, null);
        DeltaCapture capture = new DeltaCapture();
        AiMessage result = runtime.stream(MESSAGES, List.of(), capture);
        assertEquals("fallback text", result.text());
        assertEquals(List.of("fallback text"), capture.deltas);
        assertNullStreaming(runtime);
    }

    private static void assertNullStreaming(LangChain4jRuntime runtime) {
        assertTrue(runtime.streaming() == null);
        assertFalse(runtime.chat() == null);
    }

    @Test
    void streamingErrorSurfacesAsRuntimeException() {
        ScriptedModels.ScriptedStreamingModel streaming = new ScriptedModels.ScriptedStreamingModel(
                List.of(ScriptedModels.ScriptedResponse.failing(new RuntimeException("boom mid-stream"))));
        LangChain4jRuntime runtime = new LangChain4jRuntime(
                new ScriptedModels.ScriptedChatModel(List.of()), streaming, "scripted-main", false, null);
        RuntimeException exc = assertThrows(RuntimeException.class,
                () -> runtime.stream(MESSAGES, List.of(), new DeltaCapture()));
        assertEquals("boom mid-stream", exc.getMessage(), "onError 的原始异常上抛");
    }

    @Test
    void scriptedModelExhaustionThrows() {
        // 脚本用尽（对应 Python RuntimeError: scripted responses exhausted）。
        ScriptedModels.ScriptedChatModel chat = new ScriptedModels.ScriptedChatModel(List.of());
        IllegalStateException exc = assertThrows(IllegalStateException.class,
                () -> chat.doChat(dev.langchain4j.model.chat.request.ChatRequest.builder()
                        .messages(MESSAGES)
                        .build()));
        assertEquals("ScriptedChatModel: no more responses", exc.getMessage());
    }

    // ── LLM 用量观测（UsageSinks.llmMetricsSink） ───────────────────────────

    @AfterEach
    void restoreDefaultCounter() {
        // 估算口径经 ContextEngine 的全局计量器：用后恢复默认
        //（JTokkit cl100k），防串扰（ContextEngineTest 同款约定）。
        ContextEngine.setTokenCounter(null);
    }

    /** 预算边界测试用确定性计量器（估算口径与手算一致，ContextEngineTest 同款）。 */
    private static void useEstimator() {
        ContextEngine.setTokenCounter(EstimatingTokenCounter.INSTANCE);
    }

    /** 20 个 ASCII 字符：估算器口径 5 token，+4/条 固定开销 → 每条 9（估算公式可手算）。 */
    private static UserMessage meteredHuman() {
        return UserMessage.from("x".repeat(20));
    }

    @Test
    void profileCarriesThroughConstructorWithMainFallback() {
        // 9 参 canonical：profile 原样承载（对账分面）；null/空白防御回落
        // "main"；旧 8/5 参重载委托后缺省主档。
        ScriptedModels.ScriptedChatModel chat = new ScriptedModels.ScriptedChatModel(List.of());
        assertEquals("fast", new LangChain4jRuntime(chat, null, "p-fast", false, 0, 0, 1.0, null, "fast").profile());
        assertEquals("main", new LangChain4jRuntime(chat, null, "p-null", false, 0, 0, 1.0, null, null).profile());
        assertEquals("main", new LangChain4jRuntime(chat, null, "p-blank", false, 0, 0, 1.0, null, "   ").profile());
        assertEquals("main", new LangChain4jRuntime(chat, null, "p-eight", false, 0, 0, 1.0, null).profile(),
                "旧 8 参 canonical 委托 main");
        assertEquals("main", new LangChain4jRuntime(chat, null, "p-legacy", false, null).profile(),
                "旧 5 参形态缺省主档");
    }

    /** 从 Prometheus 文本中读取指定前缀行的数值（无该行返回 0）。 */
    private static long metricValue(String body, String linePrefix) {
        for (String line : body.split("\n")) {
            if (line.startsWith(linePrefix)) {
                return Long.parseLong(line.substring(linePrefix.length()).trim());
            }
        }
        return 0;
    }

    @Test
    void llmMetricsSinkRecordsTokensAndCalls() {
        // UsageSinks.llmMetricsSink 把 (model, usage) 转投 Metrics.llm()：
        // input/output 分列累加，每次调用 calls +1；usage=null 只计次数。
        String inPrefix = "llm_tokens_total{direction=\"input\",profile=\"main\"} ";
        String outPrefix = "llm_tokens_total{direction=\"output\",profile=\"main\"} ";
        String callsPrefix = "llm_calls_total{profile=\"main\"} ";
        String before = Metrics.llm().renderLlmMetrics();
        long inBefore = metricValue(before, inPrefix);
        long outBefore = metricValue(before, outPrefix);
        long callsBefore = metricValue(before, callsPrefix);

        var sink = UsageSinks.llmMetricsSink("main");
        sink.accept("model-a", new TokenUsage(11, 7));
        sink.accept("model-b", null);

        String after = Metrics.llm().renderLlmMetrics();
        assertEquals(inBefore + 11, metricValue(after, inPrefix));
        assertEquals(outBefore + 7, metricValue(after, outPrefix));
        assertEquals(callsBefore + 2, metricValue(after, callsPrefix));
    }

    @Test
    void llmMetricsSinkRejectsUnknownProfile() {
        assertThrows(IllegalArgumentException.class, () -> UsageSinks.llmMetricsSink("turbo"));
    }

    @Test
    void nonStreamFallbackDeliversUsageToSink() {
        // 非流式回退（streaming 缺席）同样是真实调用：usage 照常投递 sink。
        TokenUsage usage = new TokenUsage(4, 6);
        ScriptedModels.ScriptedChatModel chat = new ScriptedModels.ScriptedChatModel(
                List.of(ScriptedModels.ScriptedResponse.of("fallback text", usage)));
        List<TokenUsage> usages = new ArrayList<>();
        LangChain4jRuntime runtime = new LangChain4jRuntime(
                chat, null, "scripted-main", false, (model, u) -> usages.add(u));
        runtime.stream(MESSAGES, List.of(), new DeltaCapture());
        assertEquals(1, usages.size());
        assertSame(usage, usages.get(0));
    }

    // ── 缓做池 #19：上下文窗口压力观测（est / contextWindowTokens） ────────

    @Test
    void invokeObservesContextPressureWhenWindowConfigured() {
        // 窗口已配置（>0）：invoke 一次后 last = est/window——两条 metered
        // 消息 est=18（9/条），window=100 → 0.1800；首次观测 high==last。
        // Metrics.context() 是进程级单例：独特 model 名隔离（#340 同款约定）。
        useEstimator();
        ScriptedModels.ScriptedChatModel chat =
                new ScriptedModels.ScriptedChatModel(List.of(ScriptedModels.ScriptedResponse.of("ok")));
        String model = "ctx-win-" + System.nanoTime();
        LangChain4jRuntime runtime = new LangChain4jRuntime(
                chat, null, model, false, 100, 0, 1.0, null, "main");
        runtime.invoke(List.of(meteredHuman(), meteredHuman()));
        String body = Metrics.context().renderContextMetrics();
        assertTrue(body.contains("llm_context_pressure{model=\"" + model
                        + "\",profile=\"main\",stat=\"last\"} 0.1800"),
                "last 应等于 est/window = 18/100");
        assertTrue(body.contains("llm_context_pressure{model=\"" + model
                        + "\",profile=\"main\",stat=\"high\"} 0.1800"),
                "首次观测 high==last");
    }

    @Test
    void contextPressureMayExceedOneWhenWindowTiny() {
        // 占用比 > 1 合法（估算输入超窗口——压力大正是要观测的信号），
        // 不做钳制：window=10 < est=18 → 1.8000。
        useEstimator();
        ScriptedModels.ScriptedChatModel chat =
                new ScriptedModels.ScriptedChatModel(List.of(ScriptedModels.ScriptedResponse.of("ok")));
        String model = "ctx-over-" + System.nanoTime();
        LangChain4jRuntime runtime = new LangChain4jRuntime(
                chat, null, model, false, 10, 0, 1.0, null, "main");
        runtime.invoke(List.of(meteredHuman(), meteredHuman()));
        assertTrue(Metrics.context().renderContextMetrics()
                        .contains("llm_context_pressure{model=\"" + model
                                + "\",profile=\"main\",stat=\"last\"} 1.8000"),
                "超窗压力应原样发射（18/10=1.8），不钳制到 1");
    }

    @Test
    void zeroWindowRuntimeEmitsNoPressureKey() {
        // 窗口未配置（=0）的运行时不产生键——分母缺失，NaN 无意义。
        useEstimator();
        ScriptedModels.ScriptedChatModel chat =
                new ScriptedModels.ScriptedChatModel(List.of(ScriptedModels.ScriptedResponse.of("ok")));
        String model = "ctx-zero-" + System.nanoTime();
        LangChain4jRuntime runtime = new LangChain4jRuntime(
                chat, null, model, false, 0, 0, 1.0, null, "main");
        runtime.invoke(List.of(meteredHuman(), meteredHuman()));
        // 窗口未配置：压力键缺席（估算口径与窗口无关，只是不发射）。
        assertFalse(Metrics.context().renderContextMetrics().contains("model=\"" + model + "\""),
                "window=0 不应产生压力键");
    }

    @Test
    void failedInvokeStillRecordsUsageCallWithNullUsage() {
        // X6：失败调用同样计次（token 按 0 记）。
        ScriptedModels.ScriptedChatModel chat = new ScriptedModels.ScriptedChatModel(List.of(
                ScriptedModels.ScriptedResponse.failing(new IllegalStateException("boom"))));
        List<String> models = new ArrayList<>();
        List<TokenUsage> usages = new ArrayList<>();
        LangChain4jRuntime runtime = new LangChain4jRuntime(chat, null, "scripted-main", false,
                (model, usage) -> {
                    models.add(model);
                    usages.add(usage);
                });
        assertThrows(IllegalStateException.class, () -> runtime.invoke(MESSAGES));
        assertEquals(List.of("scripted-main"), models);
        assertEquals(1, usages.size());
        org.junit.jupiter.api.Assertions.assertNull(usages.get(0));
    }

    @Test
    void failedStreamStillRecordsUsageCallWithNullUsage() {
        ScriptedModels.ScriptedStreamingModel streaming =
                new ScriptedModels.ScriptedStreamingModel(List.of(
                        ScriptedModels.ScriptedResponse.failing(
                                new IllegalStateException("stream boom"))));
        List<String> models = new ArrayList<>();
        List<TokenUsage> usages = new ArrayList<>();
        LangChain4jRuntime runtime = new LangChain4jRuntime(
                new ScriptedModels.ScriptedChatModel(List.of()), streaming, "scripted-main",
                false, (model, usage) -> {
                    models.add(model);
                    usages.add(usage);
                });
        assertThrows(IllegalStateException.class,
                () -> runtime.stream(MESSAGES, List.of(), delta -> {}));
        assertEquals(List.of("scripted-main"), models);
        assertEquals(1, usages.size());
        org.junit.jupiter.api.Assertions.assertNull(usages.get(0));
    }
}
