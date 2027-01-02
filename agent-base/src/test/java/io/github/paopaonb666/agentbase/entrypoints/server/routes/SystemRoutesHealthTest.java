package io.github.paopaonb666.agentbase.entrypoints.server.routes;

import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.run.RunHealth;
import io.github.paopaonb666.agentbase.core.tools.AgentTool;
import io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.lang.reflect.Constructor;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * /health 渲染矩阵（roadmap #294）：组件映射（checkpointer 三态、model
 * 四态、memory 可选）、degraded 判定与组件序。运行时经反射
 * 构造（包私有构造器），探活走 SystemRoutes.probeModel 的包内重载预热
 * TTL 缓存——health() 命中缓存后不打真实网络。
 */
class SystemRoutesHealthTest {

    @BeforeEach
    void resetRunHealthBefore() {
        RunHealth.reset();
    }

    @AfterEach
    void resetRunHealthAfter() {
        RunHealth.reset();
    }

    // ── 桩基建 ────────────────────────────────────────────────────────────

    private static AgentRuntime buildRuntime(Settings settings, Object checkpointer,
                                             Object memory) throws Exception {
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
        return ctor.newInstance(settings, null, Map.of(), null, checkpointer, null,
                null, memory, null, null);
    }

    @SuppressWarnings("unchecked")
    private static SystemRoutes routes(AgentRuntime runtime) {
        return new SystemRoutes(runtime, new AuthBackends.HmacHeaderAuth());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> healthOf(AgentRuntime runtime) {
        return (Map<String, Object>) routes(runtime).health();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> components(Map<String, Object> health) {
        return (Map<String, String>) health.get("components");
    }

    private static Settings settingsWith(String apiKey, String baseUrl, boolean probe) {
        return Settings.load(java.util.Map.of(
                "ENV", "development",
                "LLM_API_KEY", apiKey,
                "LLM_BASE_URL", baseUrl,
                "HEALTH_PROBE_MODEL", probe ? "true" : "false"), null);
    }

    // ── 组件矩阵 ──────────────────────────────────────────────────────────

    @Test
    void checkpointerComponentCoversThreeStates() throws Exception {
        // 缺席 ≠ 故障：未配置 checkpointer 报 unconfigured（仍算 degraded？——
        // unconfigured 不是 "ok"，整体状态转 degraded，这是刻意的）。
        Settings s = settingsWith("", "http://health-unconfigured", false);
        Map<String, String> c = components(healthOf(buildRuntime(s, null, null)));
        assertEquals("unconfigured", c.get("checkpointer"));
        assertEquals("degraded", healthOf(buildRuntime(s, null, null)).get("status"));

        var healthy = Mockito.mock(io.github.paopaonb666.agentbase.core.graph.Checkpointer.class);
        Mockito.when(healthy.healthy()).thenReturn(true);
        assertEquals("ok", components(
                healthOf(buildRuntime(s, healthy, null))).get("checkpointer"));

        var sick = Mockito.mock(io.github.paopaonb666.agentbase.core.graph.Checkpointer.class);
        Mockito.when(sick.healthy()).thenReturn(false);
        Map<String, Object> sickHealth = healthOf(buildRuntime(s, sick, null));
        assertEquals("error", components(sickHealth).get("checkpointer"));
        assertEquals("degraded", sickHealth.get("status"));
    }

    @Test
    void modelComponentCoversUnconfiguredMisconfiguredAndProbe() throws Exception {
        // 未配 apiKey → unconfigured（探活也不该打）。
        Settings bare = settingsWith("", "http://health-bare-" + System.nanoTime(), true);
        Map<String, String> c = components(healthOf(buildRuntime(bare, null, null)));
        assertEquals("unconfigured", c.get("model"));

        // baseUrl 非 http(s) → misconfigured（明示配置错误而不是探活失败）。
        Settings wrong = settingsWith("sk-x", "not-a-url", true);
        assertEquals("misconfigured", components(
                healthOf(buildRuntime(wrong, null, null))).get("model"));

        // 探活开启：先用包内重载预热 TTL 缓存（假 fetcher 应答 2xx+data 数组），
        // health() 命中缓存 → ok，不打真实网络。
        String url = "http://health-probe-" + System.nanoTime();
        Settings probed = settingsWith("sk-x", url, true);
        var fetcher = new SystemRoutes.ModelsFetcher() {
            @Override
            public java.net.http.HttpResponse<String> fetch(String u, String apiKey) {
                var r = Mockito.mock(java.net.http.HttpResponse.class);
                Mockito.when(r.statusCode()).thenReturn(200);
                Mockito.when(r.body()).thenReturn("{\"data\": []}");
                return r;
            }
        };
        assertEquals("ok", SystemRoutes.probeModel(probed, fetcher));
        var healthyCp = Mockito.mock(io.github.paopaonb666.agentbase.core.graph.Checkpointer.class);
        Mockito.when(healthyCp.healthy()).thenReturn(true);
        AgentRuntime runtime = buildRuntime(probed, healthyCp, null);
        Map<String, Object> health = healthOf(runtime);
        assertEquals("ok", components(health).get("model"));

        // 全组件 ok（memory 缺席不算降级）→ status ok。
        assertEquals("ok", health.get("status"));

        // 探活关闭（默认）：不碰网络，直接 ok。
        Settings noProbe = settingsWith("sk-x", "http://health-noprobe-" + System.nanoTime(), false);
        assertEquals("ok", components(
                healthOf(buildRuntime(noProbe, null, null))).get("model"));
    }

    @Test
    void memoryComponentOnlyWhenServiceAttached() throws Exception {
        Settings s = settingsWith("", "http://health-mem-" + System.nanoTime(), false);
        // 服务缺席：组件不出现（缺席 ≠ 降级）。
        Map<String, String> absent = components(healthOf(buildRuntime(s, null, null)));
        assertFalse(absent.containsKey("memory"));

        // 探针 ok 不改变整体；degraded 拖垮整体状态。
        AgentModule.MemoryServicePort okMemory =
                Mockito.mock(AgentModule.MemoryServicePort.class);
        Mockito.when(okMemory.healthProbe()).thenReturn("ok");
        Map<String, Object> okHealth = healthOf(buildRuntime(s, null, okMemory));
        assertEquals("ok", components(okHealth).get("memory"));

        AgentModule.MemoryServicePort sickMemory =
                Mockito.mock(AgentModule.MemoryServicePort.class);
        Mockito.when(sickMemory.healthProbe()).thenReturn("degraded");
        Map<String, Object> sickHealth = healthOf(buildRuntime(s, null, sickMemory));
        assertEquals("degraded", components(sickHealth).get("memory"));
        assertEquals("degraded", sickHealth.get("status"));
    }

    @Test
    void componentOrderIsStableForHumans() throws Exception {
        // 渲染顺序锁定（LinkedHashMap）：checkpointer → model → memory
        // → pools → sse/threads（A-#214 观测数值段尾族）。
        Settings s = settingsWith("", "http://health-order-" + System.nanoTime(), false);
        var checkpointer = Mockito.mock(io.github.paopaonb666.agentbase.core.graph.Checkpointer.class);
        Mockito.when(checkpointer.healthy()).thenReturn(true);
        AgentModule.MemoryServicePort memory =
                Mockito.mock(AgentModule.MemoryServicePort.class);
        Mockito.when(memory.healthProbe()).thenReturn("ok");
        Map<String, String> c = components(healthOf(buildRuntime(s, checkpointer, memory)));
        assertEquals("[checkpointer, mysql, model, memory, pools, sse, threads]",
                c.keySet().toString());
        assertTrue(c.containsKey("memory"));
    }

    @Test
    void sseAndThreadsComponentsReportGaugesWithoutFlippingStatus() throws Exception {
        // A-#214：sse（在飞/闸门上限；闸门缺席按 0/0）与 threads（RunRegistry
        // 活跃数）是观测数值段——不参与 ok/degraded 判定（pools 同哲学）。
        Settings s = settingsWith("", "http://health-sse-threads-" + System.nanoTime(), false);
        var checkpointer = Mockito.mock(io.github.paopaonb666.agentbase.core.graph.Checkpointer.class);
        Mockito.when(checkpointer.healthy()).thenReturn(true);
        Map<String, String> c = components(healthOf(buildRuntime(s, checkpointer, null)));
        assertTrue(c.get("sse").startsWith("inflight:0/"), String.valueOf(c.get("sse")));
        assertEquals("active:0", c.get("threads"), "无在途 run 时活跃数为 0");
        // 其余组件全 ok 时整体状态仍 ok（sse/threads 不参与判定）。
        Settings allOk = settingsWith("sk-test", "http://health-sse-ok-" + System.nanoTime(), false);
        var okRuntime = buildRuntime(allOk, checkpointer, null);
        Map<String, Object> health = healthOf(okRuntime);
        assertEquals("ok", health.get("status"));
    }

    @Test
    void poolsComponentReportsGaugesWithoutFlippingStatus() throws Exception {
        // #81：池水位是观测数值段（tool 在飞/排队/泄漏 + bg_pending），
        // 不参与 ok/degraded 判定；tools 缺席时省 tool 段。
        Settings s = settingsWith("", "http://health-pools", false);
        Map<String, String> c = components(healthOf(buildRuntime(s, null, null)));
        String pools = c.get("pools");
        assertTrue(pools != null && pools.startsWith("bg_pending:0"), String.valueOf(pools));
        assertFalse(pools.contains("tool:"), "tools 缺席应省 tool 段：" + pools);

        // 带真身工具池 + 健康 checkpointer + 已配 model：tool 段出现且数值为
        // 运行计数；其余组件全 ok 时整体状态仍 ok（pools 不参与判定）。
        var pool = io.github.paopaonb666.agentbase.core.tools.ToolPool.build(
                java.util.List.of(), java.util.List.of(), 30.0, java.util.Map.of(), null);
        var checkpointer = Mockito.mock(io.github.paopaonb666.agentbase.core.graph.Checkpointer.class);
        Mockito.when(checkpointer.healthy()).thenReturn(true);
        Settings allOkSettings = settingsWith("sk-test", "http://health-pools-ok", false);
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
        AgentRuntime withPool = ctor.newInstance(allOkSettings, null, Map.of(), pool, checkpointer, null,
                null, null, null, null);
        Map<String, Object> health = healthOf(withPool);
        String withTool = components(health).get("pools");
        assertTrue(withTool.startsWith("tool:0/0,leaked:0,"), withTool);
        assertEquals("ok", health.get("status"), "pools 数值段不得翻转整体状态");
    }

    @Test
    void toolsEndpointListsPoolSpecificationsSorted() throws Exception {
        // A-#34：/v1/tools 自描述面——池内工具名+描述+参数 schema，名字典序
        //（#16 specifications() 契约）；池缺席 → 空表。
        AgentTool alpha = new AgentTool() {
            @Override public String name() { return "alpha"; }
            @Override public String description() { return "第一个"; }
            @Override public dev.langchain4j.agent.tool.ToolSpecification specification() {
                return dev.langchain4j.agent.tool.ToolSpecification.builder()
                        .name("alpha").description("第一个").build();
            }
            @Override public String call(String argsJson, ToolContext ctx) { return ""; }
        };
        AgentTool beta = new AgentTool() {
            @Override public String name() { return "beta"; }
            @Override public String description() { return "第二个"; }
            @Override public dev.langchain4j.agent.tool.ToolSpecification specification() {
                return dev.langchain4j.agent.tool.ToolSpecification.builder()
                        .name("beta").description("第二个")
                        .parameters(dev.langchain4j.model.chat.request.json.JsonObjectSchema.builder()
                                .addStringProperty("target").build())
                        .build();
            }
            @Override public String call(String argsJson, ToolContext ctx) { return ""; }
        };
        // 注册序故意倒置——端点输出按名字稳定排序（#16）。
        var pool = io.github.paopaonb666.agentbase.core.tools.ToolPool.build(
                java.util.List.of(), java.util.List.of(beta, alpha), 30.0,
                java.util.Map.of(), null);
        var checkpointer = Mockito.mock(io.github.paopaonb666.agentbase.core.graph.Checkpointer.class);
        Mockito.when(checkpointer.healthy()).thenReturn(true);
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
        AgentRuntime withPool = ctor.newInstance(settingsWith("", "http://tools-endpoint", false),
                null, Map.of(), pool, checkpointer, null, null, null, null, null);
        Map<String, Object> out = new SystemRoutes(withPool,
                new AuthBackends.HmacHeaderAuth()).listTools();
        List<?> tools = (List<?>) out.get("tools");
        assertEquals(2, tools.size());
        Map<?, ?> first = (Map<?, ?>) tools.get(0);
        assertEquals("alpha", first.get("name"));
        assertEquals("第一个", first.get("description"));
        Map<?, ?> second = (Map<?, ?>) tools.get(1);
        assertEquals("beta", second.get("name"));
        assertTrue(second.get("parameters") instanceof String
                && !((String) second.get("parameters")).isEmpty(), "参数 schema 渲染在场");
        // 池缺席 → 空表（runtime 无池）。
        Map<String, Object> empty = new SystemRoutes(buildRuntime(
                settingsWith("", "http://tools-empty", false), null, null),
                new AuthBackends.HmacHeaderAuth()).listTools();
        assertEquals(List.of(), empty.get("tools"));
    }

    @Test
    void mcpComponentAbsentWhenNotEnabled() throws Exception {
        // #29：MCP 未启用 → 组件缺席（与 memory 可选先例同构）。
        Settings s = settingsWith("", "http://health-mcp-absent", false);
        Map<String, String> c = components(healthOf(buildRuntime(s, null, null)));
        assertFalse(c.containsKey("mcp"));
    }

    @Test
    void mcpComponentRendersOkAndDownAndFlipsOverallStatus() throws Exception {
        // #29：启用即承诺——server 断开即 degraded；down 列表按名排序。
        Settings s = settingsWith("sk-test", "http://health-mcp", false);
        var healthyCp = Mockito.mock(io.github.paopaonb666.agentbase.core.graph.Checkpointer.class);
        Mockito.when(healthyCp.healthy()).thenReturn(true);

        AgentRuntime allUp = withMcpHealth(buildRuntime(s, healthyCp, null),
                Map.of("fs", true));
        Map<String, Object> health = healthOf(allUp);
        assertEquals("ok", components(health).get("mcp"));
        assertEquals("ok", health.get("status"));

        java.util.Map<String, Boolean> mixed = new java.util.LinkedHashMap<>();
        mixed.put("alpha", true);
        mixed.put("beta", false);
        AgentRuntime oneDown = withMcpHealth(buildRuntime(s, healthyCp, null), mixed);
        Map<String, Object> degraded = healthOf(oneDown);
        assertEquals("down:beta", components(degraded).get("mcp"));
        assertEquals("degraded", degraded.get("status"));
    }

    /** 反射注入 MCP 装配句柄：mock 客户端的 connected() 即注入的健康态。 */
    private static AgentRuntime withMcpHealth(AgentRuntime runtime,
                                              Map<String, Boolean> health) throws Exception {
        java.util.Map<String, io.github.paopaonb666.agentbase.toolkit.mcp.McpClient> servers =
                new java.util.LinkedHashMap<>();
        for (Map.Entry<String, Boolean> e : health.entrySet()) {
            var client = Mockito.mock(io.github.paopaonb666.agentbase.toolkit.mcp.McpClient.class);
            Mockito.when(client.connected()).thenReturn(e.getValue());
            servers.put(e.getKey(), client);
        }
        var assembly = new io.github.paopaonb666.agentbase.toolkit.mcp.McpSources.McpAssembly(
                java.util.List.of(), Map.of(), servers);
        var field = AgentRuntime.class.getDeclaredField("mcpAssembly");
        field.setAccessible(true);
        field.set(runtime, assembly);
        return runtime;
    }

    @Test
    void redisComponentAppearsOnlyWhenAssembledAndDegradesOnError() throws Exception {
        Settings s = settingsWith("sk-" + "test", "https://api.deepseek.com/v1", false);
        var healthyCp = Mockito.mock(io.github.paopaonb666.agentbase.core.graph.Checkpointer.class);
        Mockito.when(healthyCp.healthy()).thenReturn(true);
        // REDIS_ENABLED=false（默认装配路径不走 build）→ 组件缺席，与 memory
        // 可选先例同构；status 不因缺席变 degraded。
        AgentRuntime noRedis = buildRuntime(s, healthyCp, null);
        Map<String, Object> absent = healthOf(noRedis);
        assertFalse(components(absent).containsKey("redis"));
        assertEquals("ok", absent.get("status"));
        // 装配了 Redis：ping 通 → ok；ping 挂 → error 且整体 degraded。
        var fake = new io.github.paopaonb666.agentbase.extensions.redissvc.FakeRedisService();
        Map<String, Object> ok = healthOf(withRedis(buildRuntime(s, healthyCp, null), fake));
        assertEquals("ok", components(ok).get("redis"));
        assertEquals("ok", ok.get("status"));
        fake.failPing = true;
        Map<String, Object> err = healthOf(withRedis(buildRuntime(s, healthyCp, null), fake));
        assertEquals("error", components(err).get("redis"));
        assertEquals("degraded", err.get("status"));
    }

    /** 反射注入 Redis 治理状态句柄（与 withMcpHealth 同款注入模式）。 */
    private static AgentRuntime withRedis(AgentRuntime runtime,
                                          io.github.paopaonb666.agentbase.extensions.redissvc.RedisService redis)
            throws Exception {
        var field = AgentRuntime.class.getDeclaredField("redis");
        field.setAccessible(true);
        field.set(runtime, redis);
        return runtime;
    }

    @Test
    void usageComponentReflectsWindowedHealthAndIsOmittedWhenDisabled() {
        Settings s = settingsWith("sk-test", "https://api.deepseek.com/v1", false);
        AgentRuntime runtime = Mockito.mock(AgentRuntime.class);
        Mockito.when(runtime.settings()).thenReturn(s);
        var cp = Mockito.mock(io.github.paopaonb666.agentbase.core.graph.Checkpointer.class);
        Mockito.when(cp.healthy()).thenReturn(true);
        Mockito.when(runtime.checkpointer()).thenReturn(cp);
        var recorder = Mockito.mock(io.github.paopaonb666.agentbase.core.llm.UsageRecorder.class);
        Mockito.when(recorder.enabled()).thenReturn(true);
        Mockito.when(runtime.usageRecorder()).thenReturn(recorder);

        Mockito.when(recorder.healthy()).thenReturn(false);
        Map<String, String> degraded = components(routes(runtime).health());
        assertEquals("degraded", degraded.get("usage"));
        assertEquals("degraded", routes(runtime).health().get("status"),
                "usage 降级拖垮整体健康");

        Mockito.when(recorder.healthy()).thenReturn(true);
        Map<String, Object> healed = routes(runtime).health();
        assertEquals("ok", components(healed).get("usage"));
        assertEquals("ok", healed.get("status"), "窗口过后自愈");

        Mockito.when(recorder.enabled()).thenReturn(false);
        assertFalse(components(routes(runtime).health()).containsKey("usage"),
                "recorder 关闭时不出现在组件表");
    }


    @Test
    void modelProbeRetriesTransientTimeoutAndHonorsConfiguredTimeout() {
        Settings s = Settings.load(Map.of(
                "ENV", "development",
                "LLM_API_KEY", "sk-x",
                "LLM_BASE_URL", "http://health-retry-" + System.nanoTime(),
                "HEALTH_PROBE_MODEL", "true",
                "HEALTH_PROBE_MODEL_TIMEOUT_MS", "1500",
                "HEALTH_PROBE_MODEL_RETRIES", "1"), null);
        assertEquals(1500, s.observability.healthProbeModelTimeoutMs);
        assertEquals(1, s.observability.healthProbeModelRetries);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicLong seenTimeout = new java.util.concurrent.atomic.AtomicLong();
        SystemRoutes.ModelsFetcher fetcher = new SystemRoutes.ModelsFetcher() {
            @Override
            public java.net.http.HttpResponse<String> fetch(String url, String apiKey) {
                throw new AssertionError("应调用带超时重载");
            }

            @Override
            public java.net.http.HttpResponse<String> fetch(String url, String apiKey, long timeoutMs)
                    throws Exception {
                calls.incrementAndGet();
                seenTimeout.set(timeoutMs);
                if (calls.get() == 1) {
                    throw new java.net.http.HttpConnectTimeoutException("connect timed out");
                }
                var r = Mockito.mock(java.net.http.HttpResponse.class);
                Mockito.when(r.statusCode()).thenReturn(200);
                Mockito.when(r.body()).thenReturn("{\"data\": []}");
                return r;
            }
        };
        assertEquals("ok", SystemRoutes.probeModel(s, fetcher));
        assertEquals(2, calls.get());
        assertEquals(1500L, seenTimeout.get());

        Settings exhausted = Settings.load(Map.of(
                "ENV", "development",
                "LLM_API_KEY", "sk-x",
                "LLM_BASE_URL", "http://health-exhaust-" + System.nanoTime(),
                "HEALTH_PROBE_MODEL", "true",
                "HEALTH_PROBE_MODEL_RETRIES", "2"), null);
        java.util.concurrent.atomic.AtomicInteger failCalls = new java.util.concurrent.atomic.AtomicInteger();
        SystemRoutes.ModelsFetcher failing = new SystemRoutes.ModelsFetcher() {
            @Override
            public java.net.http.HttpResponse<String> fetch(String url, String apiKey) {
                throw new AssertionError("应调用带超时重载");
            }

            @Override
            public java.net.http.HttpResponse<String> fetch(String url, String apiKey, long timeoutMs)
                    throws Exception {
                failCalls.incrementAndGet();
                throw new java.net.http.HttpConnectTimeoutException("connect timed out");
            }
        };
        assertEquals("error:net:HttpConnectTimeoutException",
                SystemRoutes.probeModel(exhausted, failing));
        assertEquals(3, failCalls.get());
    }

    @Test
    void modelSoftFlagSeparatesExternalDependencyFromReadiness() throws Exception {
        var healthyCp = Mockito.mock(io.github.paopaonb666.agentbase.core.graph.Checkpointer.class);
        Mockito.when(healthyCp.healthy()).thenReturn(true);
        Settings strict = Settings.load(Map.of(
                "ENV", "development",
                "LLM_API_KEY", "sk-x",
                "LLM_BASE_URL", "not-a-url",
                "HEALTH_PROBE_MODEL", "true",
                "HEALTH_PROBE_MODEL_SOFT", "false"), null);
        Map<String, Object> strictHealth = healthOf(buildRuntime(strict, healthyCp, null));
        assertEquals("misconfigured", components(strictHealth).get("model"));
        assertEquals("degraded", strictHealth.get("status"));

        Settings soft = Settings.load(Map.of(
                "ENV", "development",
                "LLM_API_KEY", "sk-x",
                "LLM_BASE_URL", "not-a-url",
                "HEALTH_PROBE_MODEL", "true",
                "HEALTH_PROBE_MODEL_SOFT", "true"), null);
        Map<String, Object> softHealth = healthOf(buildRuntime(soft, healthyCp, null));
        assertEquals("misconfigured", components(softHealth).get("model"));
        assertEquals("ok", softHealth.get("status"),
                "soft=true 时外部模型依赖不拖垮核心 readiness");

        // memory=degraded 表示外部 embedding 端点不可达（本地存储探活正常），
        // 属于外部依赖；soft=true 不拖垮 readiness，但本地存储 error 仍会。
        AgentModule.MemoryServicePort degradedEmbedding =
                Mockito.mock(AgentModule.MemoryServicePort.class);
        Mockito.when(degradedEmbedding.healthProbe()).thenReturn("degraded");
        Map<String, Object> strictMem = healthOf(buildRuntime(
                settingsWith("sk-x", "http://health-mem-strict-" + System.nanoTime(), false),
                healthyCp, degradedEmbedding));
        assertEquals("degraded", components(strictMem).get("memory"));
        assertEquals("degraded", strictMem.get("status"));
        Settings softMemSettings = Settings.load(Map.of(
                "ENV", "development",
                "LLM_API_KEY", "sk-x",
                "LLM_BASE_URL", "http://health-mem-soft-" + System.nanoTime(),
                "HEALTH_PROBE_MODEL_SOFT", "true"), null);
        Map<String, Object> softMem = healthOf(buildRuntime(softMemSettings, healthyCp, degradedEmbedding));
        assertEquals("degraded", components(softMem).get("memory"));
        assertEquals("ok", softMem.get("status"));

        AgentModule.MemoryServicePort brokenStore =
                Mockito.mock(AgentModule.MemoryServicePort.class);
        Mockito.when(brokenStore.healthProbe()).thenReturn("error");
        Map<String, Object> errorMem = healthOf(buildRuntime(softMemSettings, healthyCp, brokenStore));
        assertEquals("error", components(errorMem).get("memory"));
        assertEquals("degraded", errorMem.get("status"),
                "本地存储 error 不受 soft 影响，仍拖垮 readiness");
    }

    @Test
    void healthProbeConfigRejectsOutOfRangeValues() {
        assertThrows(io.github.paopaonb666.agentbase.core.config.Settings.SettingsError.class,
                () -> Settings.load(Map.of("HEALTH_PROBE_MODEL_TIMEOUT_MS", "50"), null));
        assertThrows(io.github.paopaonb666.agentbase.core.config.Settings.SettingsError.class,
                () -> Settings.load(Map.of("HEALTH_PROBE_MODEL_RETRIES", "9"), null));
    }

}
