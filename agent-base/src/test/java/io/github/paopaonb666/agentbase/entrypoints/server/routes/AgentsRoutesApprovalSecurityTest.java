package io.github.paopaonb666.agentbase.entrypoints.server.routes;

import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.ThreadId;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphBuilder;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.InMemoryCheckpointer;
import io.github.paopaonb666.agentbase.core.graph.RunConfig;
import io.github.paopaonb666.agentbase.core.graph.RunRegistry;
import io.github.paopaonb666.agentbase.core.storage.ThreadIndexRecord;
import io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends;
import io.github.paopaonb666.agentbase.entrypoints.server.HttpError;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpServletResponse;

import java.lang.reflect.Constructor;
import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 审批流安全与路由回归锁（深度审查 P0-1 / P1-4 / P1-6 / P2-8）：
 *
 * <ul>
 *   <li><b>P0-1</b>——approve/resume 的 last==null 信任路径必须接属主校验：
 *       RunRegistry 重启即空，重启后知道 thread_id 的任何用户此前可对他人
 *       线程落 approve/reject（写越权，直接决定危险工具是否执行）；</li>
 *   <li><b>P1-4</b>——handoff→planner 的计划暂停透传形态
 *       {@code handoff_target=planner;plan} 必须被 approve 的 planPending
 *       识别（此前只认 {@code equals("plan")}，approve/planView/resume
 *       三路死锁）；</li>
 *   <li><b>P1-6</b>——带 pending_approval marker 的暂停线程直接 invoke →
 *       409（图重入 + approve 旧 call_id + resume 的 provider 400 死链）；
 *       last 为非 paused 终态时 marker 是残留（残迹抑制），放行；</li>
 *   <li><b>P2-8</b>——marker.graph 指向禁用模块 → 显式 404（不再静默回退
 *       请求模块图：错图执行/裸 ISE）；存量快照（无 graph 键）的
 *       resume_node=execute 按 planner 白名单兜底路由。</li>
 * </ul>
 *
 * <p>RunRegistry.LAST 是进程级静态且无清理入口——各用例使用<b>独立</b>的
 * thread id，避免末次 run 记录跨用例泄漏改变判定语义。
 */
class AgentsRoutesApprovalSecurityTest {

    private static final AuthBackends.AuthBackend PASS_THROUGH_AUTH = new AuthBackends.AuthBackend() {
        @Override
        public String authenticate(String userIdHeader, String sigHeader, String timestampHeader,
                                   String nonceHeader, Settings settings) {
            return userIdHeader == null || userIdHeader.isEmpty() ? "default" : userIdHeader;
        }
    };

    private static ObjectProvider<io.github.paopaonb666.agentbase.extensions.costmeter.CostGovernor>
            providerOf(io.github.paopaonb666.agentbase.extensions.costmeter.CostGovernor governor) {
        return new ObjectProvider<>() {
            @Override
            public io.github.paopaonb666.agentbase.extensions.costmeter.CostGovernor getObject() {
                return governor;
            }

            @Override
            public io.github.paopaonb666.agentbase.extensions.costmeter.CostGovernor getObject(
                    Object... args) {
                return governor;
            }

            @Override
            public io.github.paopaonb666.agentbase.extensions.costmeter.CostGovernor getIfAvailable() {
                return governor;
            }

            @Override
            public io.github.paopaonb666.agentbase.extensions.costmeter.CostGovernor getIfUnique() {
                return governor;
            }
        };
    }

    private static AgentRuntime buildRuntime(Map<String, AgentModule> modules,
                                             Object checkpointer, Object threadIndex)
            throws Exception {
        return buildRuntime(modules, checkpointer, threadIndex,
                Settings.load(Map.of("ENV", "development")));
    }

    private static AgentRuntime buildRuntime(Map<String, AgentModule> modules,
                                             Object checkpointer, Object threadIndex,
                                             Settings settings)
            throws Exception {
        Constructor<AgentRuntime> ctor = AgentRuntime.class.getDeclaredConstructor(
                Settings.class, io.github.paopaonb666.agentbase.core.llm.ModelRuntime.class,
                Map.class, io.github.paopaonb666.agentbase.core.tools.ToolPool.class,
                io.github.paopaonb666.agentbase.core.graph.Checkpointer.class,
                io.github.paopaonb666.agentbase.extensions.toollog.ToolCallRecorder.class,
                io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileStore.class,
                AgentModule.MemoryServicePort.class,
                io.github.paopaonb666.agentbase.core.storage.CoreStore.class,
                AgentModule.PlanStorePort.class);
        ctor.setAccessible(true);
        return ctor.newInstance(settings, null, modules,
                null, checkpointer, null, null, null, threadIndex, null);
    }

    private static AgentsRoutes route(AgentRuntime runtime) {
        return new AgentsRoutes(runtime, PASS_THROUGH_AUTH, providerOf(null));
    }

    /** 产出 pending_approval marker 的模块（快照可被 getState 读回）。 */
    private static AgentModule markerModule(String name, Map<String, Object> marker) {
        return new AgentModule() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description() {
                return "marker module " + name;
            }

            @Override
            public CompiledGraph buildGraph(ModuleContext ctx) {
                // resume_node 必须与产出节点不同名：runLocked 对「resume_node
                // 自身完成」的 marker 会清除（续跑节点消费语义）——同名会让
                // 快照里的 marker 在 seedPause 落盘前就被摘掉。resume-here
                // 节点同时是 resume 重入的落点（存在即可，返回空更新）。
                return GraphBuilder.begin()
                        .addNode("gate", (state, nodeCtx) -> Map.of("pending_approval", marker))
                        .addNode("resume-here", (state, nodeCtx) -> Map.of())
                        .entry("gate")
                        .addEdge("gate", "resume-here")
                        .addEdge("resume-here", GraphBuilder.END)
                        .compile(ctx.checkpointer(), name);
            }

            @Override
            public List<io.github.paopaonb666.agentbase.core.tools.AgentTool> getTools() {
                return List.of();
            }
        };
    }

    /** CoreStore 代理桩：getThreadIndex 恒返回属主行（其余方法默认 null）。 */
    private static Object proxyIndex(String fullThreadId, String owner) {
        return Proxy.newProxyInstance(
                io.github.paopaonb666.agentbase.core.storage.CoreStore.class.getClassLoader(),
                new Class<?>[]{io.github.paopaonb666.agentbase.core.storage.CoreStore.class},
                (proxy, method, args) -> {
                    if ("getThreadIndex".equals(method.getName())) {
                        return owner == null ? null
                                : ThreadIndexRecord.create(fullThreadId, owner, "chat", "标题");
                    }
                    // 原子认领：属主在席即返回权威行（treePrepare 的 claim
                    // 比对 claimed.userId()——null 会在生产语义之外 NPE）。
                    if ("claimThreadIndex".equals(method.getName())) {
                        return owner == null ? null
                                : ThreadIndexRecord.create(fullThreadId, owner, "chat", "标题");
                    }
                    if ("nextNodeSeq".equals(method.getName())) {
                        return 0;
                    }
                    if ("listNodes".equals(method.getName())) {
                        return List.of();
                    }
                    if ("setCurrentNode".equals(method.getName())) {
                        return Boolean.TRUE;
                    }
                    if ("updateNodeMeta".equals(method.getName())) {
                        return Boolean.FALSE;
                    }
                    return null;
                });
    }

    /** 跑一轮 marker 图，把 pending_approval marker 落进 checkpointer 快照。 */
    private static void seedPause(AgentRuntime runtime, String module, String threadId,
                                  Map<String, Object> marker) {
        CompiledGraph graph = runtime.graph(module);
        graph.stream(
                new GraphState(List.of(UserMessage.from("go")), Map.of()),
                new RunConfig(new ThreadId(module, threadId).toString(), "owner-a", 25),
                event -> {
                });
    }

    private static Map<String, Object> toolPauseMarker() {
        Map<String, Object> marker = new LinkedHashMap<>();
        marker.put("resume_node", "resume-here");
        marker.put("detail", "pending_calls=1;tools=current_time");
        marker.put("calls", List.of(Map.of("id", "c1", "name", "current_time")));
        marker.put("graph", "chat");
        return marker;
    }

    // ══ P0-1：跨重启的 approve/resume 属主校验 ═══════════════════════════

    @Test
    void approveIsOwnerCheckedOnRestartedThread() throws Exception {
        Map<String, Object> marker = toolPauseMarker();
        AgentRuntime runtime = buildRuntime(Map.of("chat", markerModule("chat", marker)),
                new InMemoryCheckpointer(), proxyIndex("chat:asec1", "owner-a"));
        seedPause(runtime, "chat", "asec1", marker);
        AgentsRoutes routes = route(runtime);
        // 非属主（RunRegistry 无记录 = 重启后形态）→ 404，绝不能落账。
        HttpError error = assertThrows(HttpError.class, () -> routes.approveToolCall(
                "chat", "asec1", "c1", Map.of("decision", "approve"),
                "mallory", null, null, null));
        assertEquals(404, error.status());
        // 钉力补强（质量门审计③）：注释声称"绝不能落账"——必须断言账本
        // 确实没有 mallory 的决定（threadOwnerOr404 在 record 之前的顺序
        // 被显式锁死，重排即此断言失败）。
        assertEquals(io.github.paopaonb666.agentbase.core.tools.ApprovalLedger.Status.ABSENT,
                io.github.paopaonb666.agentbase.core.tools.ApprovalLedger
                        .status(new ThreadId("chat", "asec1").toString(), "c1", 0));
        // 属主正常落账。
        Map<String, Object> out = routes.approveToolCall(
                "chat", "asec1", "c1", Map.of("decision", "approve"),
                "owner-a", null, null, null);
        assertEquals("approve", out.get("decision"));
    }

    @Test
    void resumeIsOwnerCheckedOnRestartedThread() throws Exception {
        Map<String, Object> marker = toolPauseMarker();
        AgentRuntime runtime = buildRuntime(Map.of("chat", markerModule("chat", marker)),
                new InMemoryCheckpointer(), proxyIndex("chat:asec2", "owner-a"));
        seedPause(runtime, "chat", "asec2", marker);
        AgentsRoutes routes = route(runtime);
        MockHttpServletResponse response = new MockHttpServletResponse();
        HttpError error = assertThrows(HttpError.class, () -> routes.resumeThread(
                "chat", "asec2", response, "mallory", null, null, null));
        assertEquals(404, error.status());
        // 属主可进入续跑（返回 emitter）。
        MockHttpServletResponse ok = new MockHttpServletResponse();
        assertNotNull(routes.resumeThread("chat", "asec2", ok, "owner-a", null, null, null));
    }

    @Test
    void approveOnSnapshotlessThreadStill404s() throws Exception {
        // 索引有行但快照缺席（无 marker）：call_id 校验掩蔽 404。
        AgentRuntime runtime = buildRuntime(Map.of("chat", markerModule("chat", toolPauseMarker())),
                new InMemoryCheckpointer(), proxyIndex("chat:asec1", "owner-a"));
        AgentsRoutes routes = route(runtime);
        HttpError error = assertThrows(HttpError.class, () -> routes.approveToolCall(
                "chat", "asec1", "c1", Map.of("decision", "approve"),
                "owner-a", null, null, null));
        assertEquals(404, error.status());
    }

    // ══ P1-4：handoff→planner 计划暂停的透传识别 ═════════════════════════

    @Test
    void planPauseDetailRecognitionCoversHandoffPrefix() {
        assertTrue(AgentsRoutes.isPlanPauseDetail("plan"));
        assertTrue(AgentsRoutes.isPlanPauseDetail("handoff_target=planner;plan"),
                "supervisor handoff→planner 的透传形态此前三路死锁");
        assertFalse(AgentsRoutes.isPlanPauseDetail("pending_calls=1;tools=x"));
        assertFalse(AgentsRoutes.isPlanPauseDetail("handoff_target=chat;pending_calls=1;tools=x"));
    }

    @Test
    void approvePlanCallIdAcceptsHandoffPrefixedDetail() throws Exception {
        Map<String, Object> marker = new LinkedHashMap<>();
        marker.put("resume_node", "resume-here");
        marker.put("detail", "handoff_target=planner;plan");
        marker.put("graph", "chat");
        AgentRuntime runtime = buildRuntime(Map.of("chat", markerModule("chat", marker)),
                new InMemoryCheckpointer(), proxyIndex("chat:asec3", "owner-a"));
        seedPause(runtime, "chat", "asec3", marker);
        AgentsRoutes routes = route(runtime);
        Map<String, Object> out = routes.approveToolCall(
                "chat", "asec3", "plan", Map.of("decision", "approve"),
                "owner-a", null, null, null);
        assertEquals("plan", out.get("call_id"), "保留键 plan 在透传形态下可审批");
    }

    // ══ P1-6：暂停线程直接 invoke → 409 ══════════════════════════════════

    @Test
    void invokeOnPausedThreadGives409PointingAtResume() throws Exception {
        Map<String, Object> marker = toolPauseMarker();
        AgentRuntime runtime = buildRuntime(Map.of("chat", markerModule("chat", marker)),
                new InMemoryCheckpointer(), proxyIndex("chat:asec4", "owner-a"));
        seedPause(runtime, "chat", "asec4", marker);
        AgentsRoutes routes = route(runtime);
        HttpError error = assertThrows(HttpError.class, () -> routes.invoke(
                "chat",
                new AgentsRoutes.InvokeRequest("新消息", "asec4", null, "chat", null, false),
                new MockHttpServletResponse(), "owner-a", null, null, null));
        assertEquals(409, error.status());
        assertTrue(error.getMessage().contains("resume"), error.getMessage());
    }

    @Test
    void invokeAllowsResidueMarkerAfterTerminalRun() throws Exception {
        // 残迹抑制语义保留：marker 在场但 last 终态非 paused（该 marker 是
        // 上一次暂停的残留）→ invoke 放行（不 409）。
        Map<String, Object> marker = toolPauseMarker();
        AgentRuntime runtime = buildRuntime(Map.of("chat", markerModule("chat", marker)),
                new InMemoryCheckpointer(), proxyIndex("chat:asec5", "owner-a"));
        seedPause(runtime, "chat", "asec5", marker);
        RunRegistry.recordLastRun(
                new ThreadId("chat", "asec5").toString(), "owner-a", "run-1", "done");
        AgentsRoutes routes = route(runtime);
        // marker 残留 + last=done → 放行（返回 emitter 即通过防重入探针）。
        assertNotNull(routes.invoke("chat",
                new AgentsRoutes.InvokeRequest("新消息", "asec5", null, "chat", null, false),
                new MockHttpServletResponse(), "owner-a", null, null, null));
    }

    // ══ P2-8：marker.graph 指向禁用模块 → 404；存量快照白名单兜底 ═════════

    @Test
    void resumeWithDisabledSourceModuleGives404() throws Exception {
        Map<String, Object> marker = toolPauseMarker();
        marker.put("graph", "writer");
        AgentRuntime runtime = buildRuntime(Map.of("chat", markerModule("chat", marker)),
                new InMemoryCheckpointer(), proxyIndex("chat:asec6", "owner-a"));
        seedPause(runtime, "chat", "asec6", marker);
        AgentsRoutes routes = route(runtime);
        MockHttpServletResponse response = new MockHttpServletResponse();
        HttpError error = assertThrows(HttpError.class, () -> routes.resumeThread(
                "chat", "asec6", response, "owner-a", null, null, null));
        assertEquals(404, error.status());
        assertTrue(error.getMessage().contains("已禁用"), error.getMessage());
    }

    @Test
    void resumeLegacyExecuteSnapshotRoutesPlanner() throws Exception {
        // 存量快照兜底（P2-8）：无 graph 键 + resume_node=execute → planner
        // 白名单路由。chat 桩图没有 execute 节点——若未路由，resume 的异步
        // 执行会 IllegalStateException（未知节点 execute）；planner 的
        // execute 节点置位副作用标志，轮询到位即证明路由正确。
        Map<String, Object> legacyMarker = new LinkedHashMap<>();
        legacyMarker.put("resume_node", "execute");
        legacyMarker.put("detail", "plan");
        // 无 graph 键（5c3c6a1 之前的存量形态）。
        java.util.concurrent.atomic.AtomicBoolean plannerRan =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        AgentModule legacyChat = new AgentModule() {
            @Override
            public String name() {
                return "chat";
            }

            @Override
            public String description() {
                return "legacy chat without execute node";
            }

            @Override
            public CompiledGraph buildGraph(ModuleContext ctx) {
                return GraphBuilder.begin()
                        .addNode("gate", (state, nodeCtx) -> Map.of("pending_approval", legacyMarker))
                        .entry("gate")
                        .addEdge("gate", GraphBuilder.END)
                        .compile(ctx.checkpointer(), "chat");
            }

            @Override
            public List<io.github.paopaonb666.agentbase.core.tools.AgentTool> getTools() {
                return List.of();
            }
        };
        AgentModule planner = new AgentModule() {
            @Override
            public String name() {
                return "planner";
            }

            @Override
            public String description() {
                return "planner with execute node";
            }

            @Override
            public CompiledGraph buildGraph(ModuleContext ctx) {
                return GraphBuilder.begin()
                        .addNode("execute", (state, nodeCtx) -> {
                            plannerRan.set(true);
                            return Map.of();
                        })
                        .entry("execute")
                        .addEdge("execute", GraphBuilder.END)
                        .compile(ctx.checkpointer(), "planner");
            }

            @Override
            public List<io.github.paopaonb666.agentbase.core.tools.AgentTool> getTools() {
                return List.of();
            }
        };
        AgentRuntime runtime = buildRuntime(Map.of("chat", legacyChat, "planner", planner),
                new InMemoryCheckpointer(), proxyIndex("chat:asec7", "owner-a"));
        // 直写 checkpointer 模拟存量快照（绕过 CompiledGraph 的 graph 补齐：
        // 真实存量快照持久化于 5c3c6a1 之前，从未经过新写入路径的 enrich）。
        runtime.checkpointer().put(new ThreadId("chat", "asec7").toString(),
                new GraphState(
                        List.of(dev.langchain4j.data.message.UserMessage.from("go")),
                        Map.of("pending_approval", legacyMarker)));
        AgentsRoutes routes = route(runtime);
        MockHttpServletResponse ok = new MockHttpServletResponse();
        assertNotNull(routes.resumeThread("chat", "asec7", ok, "owner-a", null, null, null));
        // resume 异步执行：轮询 planner 的 execute 节点副作用（路由错误时
        // chat 图无 execute 节点，标志永不置位 → 超时断言失败）。
        for (int i = 0; i < 60 && !plannerRan.get(); i++) {
            Thread.sleep(50);
        }
        RunRegistry.LastRun trace = RunRegistry.lastRun(new ThreadId("chat", "asec7").toString());
        assertTrue(plannerRan.get(), "存量 execute 快照必须白名单路由到 planner 图（lastRun="
                + (trace == null ? "null" : trace.termination()) + "）");
    }

    // ══ F-02：production 下线程索引缺席 → invoke 503 拒绝 ═════════════════

    @Test
    void invokeRejectsProductionWithoutThreadIndex() throws Exception {
        // 索引缺席（null）+ production：无索引即无属主校验，写路径 503 拒绝
        // （#82 读路径 fail-safe 的写侧对应物；修复前静默跳过预检与认领）。
        Settings prod = Settings.load(java.util.Map.of(
                "ENV", "production", "LLM_API_KEY", "sk-x", "RATE_LIMIT_PER_MINUTE", "60"));
        AgentRuntime runtime = buildRuntime(Map.of("chat", markerModule("chat", toolPauseMarker())),
                new InMemoryCheckpointer(), null, prod);
        AgentsRoutes routes = route(runtime);
        HttpError error = assertThrows(HttpError.class, () -> routes.invoke(
                "chat",
                new AgentsRoutes.InvokeRequest("消息", "f02a", null, "chat", null, false),
                new MockHttpServletResponse(), "owner-a", null, null, null));
        assertEquals(503, error.status());
        assertTrue(error.getMessage().contains("fail-safe"), error.getMessage());
        // development：同形态放行（降级豁免——本地开发语义保留）。
        AgentRuntime dev = buildRuntime(Map.of("chat", markerModule("chat", toolPauseMarker())),
                new InMemoryCheckpointer(), null);
        assertNotNull(route(dev).invoke("chat",
                new AgentsRoutes.InvokeRequest("消息", "f02b", null, "chat", null, false),
                new MockHttpServletResponse(), "owner-a", null, null, null));
    }

    // ══ F-13：preRegister 属主冲突 → 404 掩蔽（不再 500）══════════════════

    @Test
    void invokeTranslatesRegisterOwnerConflictTo404() throws Exception {
        // 在途 run 句柄属主与本请求不一致（跨用户形态）：此前裸 ISE → 500
        // 泄漏「他人活跃 run」；现在与其他线程面同款 404 掩蔽（register 本身
        // 的 ISE 行为由 CompiledGraphTest 锁定，翻译只做在路由层）。
        AgentRuntime runtime = buildRuntime(Map.of("chat", markerModule("chat", toolPauseMarker())),
                new InMemoryCheckpointer(), proxyIndex("chat:f13a", "owner-a"));
        String fullThreadId = new ThreadId("chat", "f13a").toString();
        RunRegistry.RunHandle foreign = RunRegistry.register(fullThreadId, "mallory");
        try {
            AgentsRoutes routes = route(runtime);
            HttpError error = assertThrows(HttpError.class, () -> routes.invoke(
                    "chat",
                    new AgentsRoutes.InvokeRequest("消息", "f13a", null, "chat", null, false),
                    new MockHttpServletResponse(), "owner-a", null, null, null));
            assertEquals(404, error.status());
        } finally {
            RunRegistry.unregister(fullThreadId, foreign);
        }
    }
}
