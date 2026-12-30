package io.github.paopaonb666.agentbase.entrypoints.server.routes;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphBuilder;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.InMemoryCheckpointer;
import io.github.paopaonb666.agentbase.core.graph.RunConfig;
import io.github.paopaonb666.agentbase.core.graph.RunRegistry;
import io.github.paopaonb666.agentbase.core.llm.ModelRuntime;
import io.github.paopaonb666.agentbase.core.storage.MemoryCoreStore;
import io.github.paopaonb666.agentbase.core.storage.MessageNodeRecord;
import io.github.paopaonb666.agentbase.core.tools.AgentTool;
import io.github.paopaonb666.agentbase.core.tools.ToolPool;
import io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends;
import io.github.paopaonb666.agentbase.entrypoints.server.ErrorCode;
import io.github.paopaonb666.agentbase.entrypoints.server.HttpError;
import io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileInfo;
import io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileStore;
import io.github.paopaonb666.agentbase.modules.miner.MinerModule;
import io.github.paopaonb666.agentbase.modules.miner.graph.MinerState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.lang.reflect.Constructor;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 任务路由（ADR-014 决策 9）+ regenerate 路由（账本 C5/C6）+ 附件去重/
 * 忽略（C8/C9）+ continue 端点（ADR-014）的 HTTP 层回归锁。
 */
class AgentsRoutesMinerTest {

    private static final AuthBackends.AuthBackend PASS_THROUGH_AUTH =
            (userId, sig, ts, nonce, settings) ->
                    userId == null || userId.isEmpty() ? "default" : userId;

    private static final String MINING_GOAL = "挖掘我国的所有万人领军专家，姓名 单位 入选年份 研究领域 职务 导师等";

    private static final class ScriptedModel implements ModelRuntime {
        private final Deque<AiMessage> script = new ArrayDeque<>();
        final List<List<ChatMessage>> received =
                Collections.synchronizedList(new ArrayList<>());

        ScriptedModel(String... responses) {
            for (String response : responses) {
                script.add(AiMessage.from(response));
            }
        }

        private synchronized AiMessage next() {
            AiMessage next = script.poll();
            if (next == null) {
                throw new IllegalStateException("scripted responses exhausted");
            }
            return next;
        }

        @Override
        public ChatModel chat() {
            return new ChatModel() {
                @Override
                public ChatResponse doChat(ChatRequest request) {
                    received.add(List.copyOf(request.messages()));
                    return ChatResponse.builder().aiMessage(next()).build();
                }
            };
        }

        @Override
        public StreamingChatModel streaming() {
            return null;
        }

        @Override
        public AiMessage stream(List<ChatMessage> messages, List<ToolSpecification> tools,
                                Consumer<String> onDelta) {
            received.add(List.copyOf(messages));
            return next();
        }

        @Override
        public AiMessage invoke(List<ChatMessage> messages) {
            received.add(List.copyOf(messages));
            return next();
        }
    }

    /** 记录输入消息的 chat 桩模块（不调用模型）。 */
    private static final class RecordingChatModule implements AgentModule {
        final List<List<ChatMessage>> inputs =
                Collections.synchronizedList(new ArrayList<>());
        volatile CountDownLatch entered = new CountDownLatch(1);

        @Override
        public String name() {
            return "chat";
        }

        @Override
        public String description() {
            return "记录输入消息的 chat 桩模块";
        }

        @Override
        public CompiledGraph buildGraph(ModuleContext ctx) {
            return GraphBuilder.singleNode("chat", (state, nodeCtx) -> {
                inputs.add(List.copyOf(state.messages()));
                entered.countDown();
                return Map.of();
            }, ctx.checkpointer());
        }

        @Override
        public List<AgentTool> getTools() {
            return List.of();
        }
    }

    private static final class BlockingChatModule implements AgentModule {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Override
        public String name() {
            return "chat";
        }

        @Override
        public String description() {
            return "阻塞 chat 桩模块";
        }

        @Override
        public CompiledGraph buildGraph(ModuleContext ctx) {
            return GraphBuilder.singleNode("chat", (state, nodeCtx) -> {
                entered.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return Map.of();
            }, ctx.checkpointer());
        }

        @Override
        public List<AgentTool> getTools() {
            return List.of();
        }
    }

    private static AgentTool tool(String name, java.util.function.Function<String, String> body) {
        return new AgentTool() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description() {
                return "miner 路由测试桩工具：" + name;
            }

            @Override
            public ToolSpecification specification() {
                return ToolSpecification.builder().name(name).description(description())
                        .parameters(JsonObjectSchema.builder().build()).build();
            }

            @Override
            public String call(String argsJson, ToolContext ctx) {
                return body.apply(argsJson);
            }
        };
    }

    private static List<AgentTool> minerTools() {
        return List.of(
                tool("web_search", args -> "[1] 张三入选\n    URL: https://a.edu/x\n    摘要: 结果"),
                tool("web_fetch", args -> "正文：张三 2018 年入选，教授"));
    }

    private static AgentRuntime runtime(Settings settings, ModelRuntime llm,
                                        Map<String, AgentModule> modules,
                                        InMemoryCheckpointer cp,
                                        MemoryCoreStore threadIndex,
                                        UploadedFileStore fileStore,
                                        List<AgentTool> tools) throws Exception {
        ToolPool pool = ToolPool.build(List.of(), tools, 30.0, Map.of(), null);
        Constructor<AgentRuntime> ctor = AgentRuntime.class.getDeclaredConstructor(
                Settings.class, ModelRuntime.class, Map.class, ToolPool.class,
                io.github.paopaonb666.agentbase.core.graph.Checkpointer.class,
                io.github.paopaonb666.agentbase.extensions.toollog.ToolCallRecorder.class,
                UploadedFileStore.class, AgentModule.MemoryServicePort.class,
                io.github.paopaonb666.agentbase.core.storage.CoreStore.class,
                AgentModule.PlanStorePort.class);
        ctor.setAccessible(true);
        AgentModule.PlanStorePort planStore = threadIndex == null ? null
                : new AgentModule.PlanStorePort() {
                    @Override
                    public void savePlan(String threadId, String module,
                                         List<Map<String, Object>> tasks, int cursor,
                                         int replans) {
                        threadIndex.savePlan(threadId, module, tasks, cursor, replans);
                    }

                    @Override
                    public Map<String, Object> getPlan(String threadId) {
                        return threadIndex.getPlan(threadId);
                    }

                    @Override
                    public void deletePlan(String threadId) {
                        threadIndex.deletePlan(threadId);
                    }
                };
        return ctor.newInstance(settings, llm, modules, pool, cp, null, fileStore, null,
                threadIndex, planStore);
    }

    private static Settings settings(Path artifacts, Map<String, String> extra) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("ENV", "development");
        env.put("MINER_ARTIFACT_DIR", artifacts.toString());
        env.putAll(extra);
        return Settings.load(env, null);
    }

    private static AgentsRoutes route(AgentRuntime runtime) {
        return new AgentsRoutes(runtime, PASS_THROUGH_AUTH);
    }

    private static SseEmitter invoke(AgentsRoutes routes, String module,
                                     AgentsRoutes.InvokeRequest body, String userId) {
        return routes.invoke(module, body, new MockHttpServletResponse(),
                userId, null, null, null);
    }

    private static HttpError httpErrorOf(java.util.concurrent.Callable<?> body) {
        return assertThrows(HttpError.class, body::call);
    }

    private static void awaitUntil(java.util.function.BooleanSupplier condition, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        assertTrue(condition.getAsBoolean(), "condition not met within " + timeoutMs + "ms");
    }

    private static String[] minerScript() {
        return new String[]{
                "{\"queries\":[\"万人计划 名单\"]}",
                "{\"candidates\":[{\"name\":\"张三\",\"unit\":\"清华大学\",\"source_url\":\"https://a.edu/x\"}]}",
                "{\"name\":\"张三\",\"unit\":\"清华大学\",\"year\":\"2018\",\"confidence\":\"高\"}"};
    }

    // ── 任务路由 ───────────────────────────────────────────────────────

    @Test
    void autoModeRoutesMiningGoalToMiner(@TempDir Path tmp) throws Exception {
        ScriptedModel model = new ScriptedModel(minerScript());
        InMemoryCheckpointer cp = new InMemoryCheckpointer();
        MemoryCoreStore store = new MemoryCoreStore();
        AgentRuntime rt = runtime(settings(tmp.resolve("artifacts"), Map.of()), model,
                Map.of("chat", new RecordingChatModule(), "miner", new MinerModule()),
                cp, store, null, minerTools());
        AgentsRoutes routes = route(rt);
        assertNotNull(invoke(routes, "chat", new AgentsRoutes.InvokeRequest(
                MINING_GOAL, "m1", null, "auto", null), "u1"));
        awaitUntil(() -> {
            GraphState s = cp.get("chat:m1");
            return s != null && MinerState.finished(s);
        }, 5000);
        assertEquals(3, model.received.size(), "scope + discover + extract");
        assertTrue(Files.exists(tmp.resolve("artifacts").resolve("m1").resolve("m1.csv")));
        assertNotNull(store.getPlan("chat:m1"));
    }

    @Test
    void autoModeKeepsPlainChatOnChatGraph(@TempDir Path tmp) throws Exception {
        ScriptedModel model = new ScriptedModel();
        RecordingChatModule chat = new RecordingChatModule();
        InMemoryCheckpointer cp = new InMemoryCheckpointer();
        AgentRuntime rt = runtime(settings(tmp.resolve("artifacts"), Map.of()), model,
                Map.of("chat", chat, "miner", new MinerModule()),
                cp, new MemoryCoreStore(), null, minerTools());
        AgentsRoutes routes = route(rt);
        assertNotNull(invoke(routes, "chat", new AgentsRoutes.InvokeRequest(
                "你好，今天天气怎么样？", "m2", null, "auto", null), "u1"));
        assertTrue(chat.entered.await(5, TimeUnit.SECONDS));
        assertEquals(0, model.received.size(), "普通对话不应进入 miner 模型调用");
        assertFalse(Files.exists(tmp.resolve("artifacts").resolve("m2")));
    }

    @Test
    void autoModeDegradesSilentlyWithoutMiner(@TempDir Path tmp) throws Exception {
        ScriptedModel model = new ScriptedModel();
        RecordingChatModule chat = new RecordingChatModule();
        InMemoryCheckpointer cp = new InMemoryCheckpointer();
        AgentRuntime rt = runtime(settings(tmp.resolve("artifacts"), Map.of()), model,
                Map.of("chat", chat), cp, new MemoryCoreStore(), null, minerTools());
        AgentsRoutes routes = route(rt);
        assertNotNull(invoke(routes, "chat", new AgentsRoutes.InvokeRequest(
                MINING_GOAL, "m3", null, "auto", null), "u1"));
        assertTrue(chat.entered.await(5, TimeUnit.SECONDS));
        assertEquals(0, model.received.size());
    }

    @Test
    void modeChatExplicitlyBypassesRouting(@TempDir Path tmp) throws Exception {
        ScriptedModel model = new ScriptedModel();
        RecordingChatModule chat = new RecordingChatModule();
        InMemoryCheckpointer cp = new InMemoryCheckpointer();
        AgentRuntime rt = runtime(settings(tmp.resolve("artifacts"), Map.of()), model,
                Map.of("chat", chat, "miner", new MinerModule()),
                cp, new MemoryCoreStore(), null, minerTools());
        AgentsRoutes routes = route(rt);
        assertNotNull(invoke(routes, "chat", new AgentsRoutes.InvokeRequest(
                MINING_GOAL, "m4", null, "chat", null), "u1"));
        assertTrue(chat.entered.await(5, TimeUnit.SECONDS));
        assertEquals(0, model.received.size());
    }

    // ── regenerate 路由（C5/C6） ───────────────────────────────────────

    @Test
    void regenerateWithoutParentRoutesMiningRound(@TempDir Path tmp) throws Exception {
        String[] script = new String[6];
        System.arraycopy(minerScript(), 0, script, 0, 3);
        System.arraycopy(minerScript(), 0, script, 3, 3);
        ScriptedModel model = new ScriptedModel(script);
        InMemoryCheckpointer cp = new InMemoryCheckpointer();
        MemoryCoreStore store = new MemoryCoreStore();
        AgentRuntime rt = runtime(settings(tmp.resolve("artifacts"), Map.of()), model,
                Map.of("chat", new RecordingChatModule(), "miner", new MinerModule()),
                cp, store, null, minerTools());
        AgentsRoutes routes = route(rt);
        assertNotNull(invoke(routes, "chat", new AgentsRoutes.InvokeRequest(
                MINING_GOAL, "reg1", null, "auto", null), "u1"));
        awaitUntil(() -> {
            GraphState s = cp.get("chat:reg1");
            return s != null && MinerState.finished(s);
        }, 5000);
        assertEquals(3, model.received.size());

        // regenerate 缺省（无 parent_node_id）：按指针回溯 human 原文路由。
        assertNotNull(invoke(routes, "chat", new AgentsRoutes.InvokeRequest(
                "", "reg1", null, "auto", null, false, null, true), "u1"));
        awaitUntil(() -> model.received.size() >= 6, 5000);
        assertEquals(6, model.received.size(), "重发挖掘轮应再次进入 miner 图");
    }

    @Test
    void regenerateMultimodalJsonNotUsedAsRoutingText(@TempDir Path tmp) throws Exception {
        ScriptedModel model = new ScriptedModel();
        RecordingChatModule chat = new RecordingChatModule();
        InMemoryCheckpointer cp = new InMemoryCheckpointer();
        MemoryCoreStore store = new MemoryCoreStore();
        String full = "chat:regimg";
        String blob = "csv" + "Q".repeat(80);
        String contentJson = "[{\"type\":\"text\",\"text\":\"看这张图\"},"
                + "{\"type\":\"image_url\",\"url\":\"data:image/png;base64,"
                + blob + "\"}]";
        store.appendNode(MessageNodeRecord.alive("n1", full, null, "human", contentJson,
                true, null, null, null, null, "[]", null, false, false, 1.0, 0, "m1"));
        store.setCurrentNode(full, "n1");
        store.claimThreadIndex(io.github.paopaonb666.agentbase.core.storage.ThreadIndexRecord
                .create(full, "u1", "chat", "看这张图"));
        AgentRuntime rt = runtime(settings(tmp.resolve("artifacts"),
                Map.of("TASK_ROUTING_PATTERNS", "csv")), model,
                Map.of("chat", chat, "miner", new MinerModule()),
                cp, store, null, minerTools());
        AgentsRoutes routes = route(rt);
        assertNotNull(invoke(routes, "chat", new AgentsRoutes.InvokeRequest(
                "", "regimg", null, "auto", null, false, "n1", true), "u1"));
        assertTrue(chat.entered.await(5, TimeUnit.SECONDS));
        assertEquals(0, model.received.size(), "多模态 JSON 串不得被当路由原文");
    }

    // ── 附件去重 / regenerate 忽略附件（C8/C9） ────────────────────────

    private static UploadedFileStore fileStore(List<UploadedFileInfo> infos,
                                               List<List<String>> getManyCalls) {
        return (UploadedFileStore) Proxy.newProxyInstance(
                UploadedFileStore.class.getClassLoader(),
                new Class<?>[]{UploadedFileStore.class},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return method.invoke(proxy, args);
                    }
                    if ("getMany".equals(method.getName())) {
                        @SuppressWarnings("unchecked")
                        List<String> ids = (List<String>) args[0];
                        getManyCalls.add(List.copyOf(ids));
                        List<UploadedFileInfo> out = new ArrayList<>();
                        for (String id : ids) {
                            for (UploadedFileInfo info : infos) {
                                if (info.fileId().equals(id)) {
                                    out.add(info);
                                }
                            }
                        }
                        return out;
                    }
                    if ("bindThread".equals(method.getName())) {
                        return null;
                    }
                    Class<?> type = method.getReturnType();
                    if (type == boolean.class) return false;
                    if (type == int.class) return 0;
                    if (type == long.class) return 0L;
                    if (type == double.class) return 0.0;
                    return null;
                });
    }

    @Test
    void duplicateAttachmentIdsInjectedOnce(@TempDir Path tmp) throws Exception {
        ScriptedModel model = new ScriptedModel();
        RecordingChatModule chat = new RecordingChatModule();
        InMemoryCheckpointer cp = new InMemoryCheckpointer();
        List<List<String>> getManyCalls = new ArrayList<>();
        UploadedFileInfo info = new UploadedFileInfo("f1", "", "", "u1", "a.txt", "txt",
                null, null, false, 10, null, "唯一附件正文标记X8", new byte[0]);
        AgentRuntime rt = runtime(settings(tmp.resolve("artifacts"), Map.of()), model,
                Map.of("chat", chat), cp, new MemoryCoreStore(),
                fileStore(List.of(info), getManyCalls), List.of());
        AgentsRoutes routes = route(rt);
        assertNotNull(invoke(routes, "chat", new AgentsRoutes.InvokeRequest(
                "看附件", "att1", List.of("f1", "f1"), "chat", null), "u1"));
        assertTrue(chat.entered.await(5, TimeUnit.SECONDS));
        assertEquals(List.of(List.of("f1")), getManyCalls, "重复附件 id 应去重后只取一次");
        int count = 0;
        for (ChatMessage message : chat.inputs.get(0)) {
            if (message instanceof SystemMessage system) {
                count += system.text().split("唯一附件正文标记X8", -1).length - 1;
            }
        }
        assertEquals(1, count, "重复附件 id 只注入一次");
    }

    @Test
    void regenerateIgnoresNewAttachments(@TempDir Path tmp) throws Exception {
        ScriptedModel model = new ScriptedModel();
        RecordingChatModule chat = new RecordingChatModule();
        InMemoryCheckpointer cp = new InMemoryCheckpointer();
        List<List<String>> getManyCalls = new ArrayList<>();
        UploadedFileInfo f1 = new UploadedFileInfo("f1", "", "", "u1", "one.txt", "txt",
                null, null, false, 10, null, "第一附件标记A1", new byte[0]);
        UploadedFileInfo f2 = new UploadedFileInfo("f2", "", "", "u1", "two.txt", "txt",
                null, null, false, 10, null, "第二附件标记B2", new byte[0]);
        AgentRuntime rt = runtime(settings(tmp.resolve("artifacts"), Map.of()), model,
                Map.of("chat", chat), cp, new MemoryCoreStore(),
                fileStore(List.of(f1, f2), getManyCalls), List.of());
        AgentsRoutes routes = route(rt);
        assertNotNull(invoke(routes, "chat", new AgentsRoutes.InvokeRequest(
                "第一问", "att2", List.of("f1"), "chat", null), "u1"));
        assertTrue(chat.entered.await(5, TimeUnit.SECONDS));
        // 等首轮异步 run 真正注销线程句柄，避免紧接着的 regenerate 撞上 THREAD_BUSY 竞态。
        awaitUntil(() -> io.github.paopaonb666.agentbase.core.graph.RunRegistry.lookup("chat:att2") == null,
                5000);
        chat.entered = new CountDownLatch(1);

        assertNotNull(invoke(routes, "chat", new AgentsRoutes.InvokeRequest(
                "", "att2", List.of("f2"), "chat", null, false, null, true), "u1"));
        assertTrue(chat.entered.await(5, TimeUnit.SECONDS));
        assertEquals(1, getManyCalls.size(), "regenerate 不得读取新附件");
        for (ChatMessage message : chat.inputs.get(1)) {
            if (message instanceof SystemMessage system) {
                assertFalse(system.text().contains("第二附件标记B2"),
                        "regenerate 请求携带的新附件被注入（C9）");
            }
        }
    }

    // ── continue 端点 ──────────────────────────────────────────────────

    @Test
    void continueUnknownModuleAndThreadGive404(@TempDir Path tmp) throws Exception {
        ScriptedModel model = new ScriptedModel();
        InMemoryCheckpointer cp = new InMemoryCheckpointer();
        AgentRuntime rt = runtime(settings(tmp.resolve("artifacts"), Map.of()), model,
                Map.of("chat", new RecordingChatModule(), "miner", new MinerModule()),
                cp, new MemoryCoreStore(), null, minerTools());
        AgentsRoutes routes = route(rt);
        HttpError unknownModule = httpErrorOf(() -> routes.continueThread(
                "nosuch", "t1", new MockHttpServletResponse(), "u1", null, null, null));
        assertEquals(404, unknownModule.status());

        HttpError unknownThread = httpErrorOf(() -> routes.continueThread(
                "miner", "nonexistent", new MockHttpServletResponse(), "u1", null, null, null));
        assertEquals(404, unknownThread.status());
        assertTrue(unknownThread.getMessage().contains("线程不存在"),
                unknownThread.getMessage());

        // 属主行在位但无 checkpoint：404「没有可续跑的状态」。
        MemoryCoreStore store = new MemoryCoreStore();
        store.claimThreadIndex(io.github.paopaonb666.agentbase.core.storage.ThreadIndexRecord
                .create("miner:nostate", "u1", "miner", "空线程"));
        AgentRuntime rt2 = runtime(settings(tmp.resolve("artifacts"), Map.of()), model,
                Map.of("miner", new MinerModule()), new InMemoryCheckpointer(), store, null,
                minerTools());
        HttpError noState = httpErrorOf(() -> route(rt2).continueThread(
                "miner", "nostate", new MockHttpServletResponse(), "u1", null, null, null));
        assertEquals(404, noState.status());
        assertTrue(noState.getMessage().contains("没有可续跑的状态"), noState.getMessage());
    }

    @Test
    void continueCompletedRunEmitsDoneWithoutModelCalls(@TempDir Path tmp) throws Exception {
        ScriptedModel model = new ScriptedModel(minerScript());
        InMemoryCheckpointer cp = new InMemoryCheckpointer();
        MemoryCoreStore store = new MemoryCoreStore();
        AgentRuntime rt = runtime(settings(tmp.resolve("artifacts"), Map.of()), model,
                Map.of("miner", new MinerModule()), cp, store, null, minerTools());
        AgentsRoutes routes = route(rt);
        assertNotNull(invoke(routes, "miner", new AgentsRoutes.InvokeRequest(
                "挖掘领军人才名单", "c1", null, "chat", null), "u1"));
        awaitUntil(() -> {
            GraphState s = cp.get("miner:c1");
            return s != null && MinerState.finished(s);
        }, 5000);
        assertEquals(3, model.received.size());
        RunRegistry.LastRun before = RunRegistry.lastRun("miner:c1");

        SseEmitter emitter = routes.continueThread("miner", "c1",
                new MockHttpServletResponse(), "u1", null, null, null);
        assertNotNull(emitter);
        awaitUntil(() -> {
            RunRegistry.LastRun last = RunRegistry.lastRun("miner:c1");
            return last != null && (before == null || !last.runId().equals(before.runId()));
        }, 5000);
        assertEquals(3, model.received.size(), "完成态 continue 不得新增模型调用");
    }

    @Test
    void continueMidExtractSkipsCompletedCandidate(@TempDir Path tmp) throws Exception {
        ScriptedModel model = new ScriptedModel(
                "{\"name\":\"李四\",\"unit\":\"北京大学\",\"year\":\"2019\",\"confidence\":\"高\"}");
        InMemoryCheckpointer cp = new InMemoryCheckpointer();
        MemoryCoreStore store = new MemoryCoreStore();
        String full = "miner:th";
        store.claimThreadIndex(io.github.paopaonb666.agentbase.core.storage.ThreadIndexRecord
                .create(full, "u1", "miner", "挖掘"));
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(MinerState.GOAL, "挖掘");
        extra.put(MinerState.SEED_QUERIES, List.of("q"));
        extra.put(MinerState.CANDIDATES, List.of(
                MinerState.newCandidate(1, "张三", "清华大学", "https://a.edu/x", "done", ""),
                MinerState.newCandidate(2, "李四", "北京大学", "https://b.edu/y", "pending", "")));
        extra.put(MinerState.RECORDS, List.of(Map.of(
                "name", "张三", "source_url", "https://a.edu/x", "confidence", "高")));
        extra.put(MinerState.ERRORS, List.of());
        extra.put(MinerState.STAGE, MinerState.STAGE_EXTRACT);
        cp.put(full, new GraphState(List.of(UserMessage.from("挖掘")), extra));

        AgentRuntime rt = runtime(settings(tmp.resolve("artifacts"), Map.of()), model,
                Map.of("miner", new MinerModule()), cp, store, null, minerTools());
        AgentsRoutes routes = route(rt);
        assertNotNull(routes.continueThread("miner", "th", new MockHttpServletResponse(),
                "u1", null, null, null));
        awaitUntil(() -> {
            GraphState s = cp.get(full);
            return s != null && MinerState.finished(s);
        }, 5000);
        assertEquals(1, model.received.size(), "只消耗李四的抽取调用");
        GraphState result = cp.get(full);
        assertEquals(2, MinerState.records(result).size());
    }

    @Test
    void continueOnBusyThreadGives409(@TempDir Path tmp) throws Exception {
        ScriptedModel model = new ScriptedModel();
        BlockingChatModule blocking = new BlockingChatModule();
        InMemoryCheckpointer cp = new InMemoryCheckpointer();
        MemoryCoreStore store = new MemoryCoreStore();
        store.claimThreadIndex(io.github.paopaonb666.agentbase.core.storage.ThreadIndexRecord
                .create("chat:busy1", "u1", "chat", "hi"));
        cp.put("chat:busy1", new GraphState(List.of(UserMessage.from("hi")), Map.of()));
        AgentRuntime rt = runtime(settings(tmp.resolve("artifacts"), Map.of()), model,
                Map.of("chat", blocking), cp, store, null, List.of());
        AgentsRoutes routes = route(rt);
        assertNotNull(invoke(routes, "chat", new AgentsRoutes.InvokeRequest(
                "hi", "busy1", null, "chat", null), "u1"));
        assertTrue(blocking.entered.await(5, TimeUnit.SECONDS));
        HttpError busy = httpErrorOf(() -> routes.continueThread("chat", "busy1",
                new MockHttpServletResponse(), "u1", null, null, null));
        assertEquals(409, busy.status());
        assertEquals(ErrorCode.THREAD_BUSY.wire(), busy.code().wire());
        blocking.release.countDown();
    }
}
