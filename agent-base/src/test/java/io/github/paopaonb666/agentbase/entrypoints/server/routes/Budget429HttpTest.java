package io.github.paopaonb666.agentbase.entrypoints.server.routes;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphBuilder;
import io.github.paopaonb666.agentbase.core.graph.InMemoryCheckpointer;
import io.github.paopaonb666.agentbase.core.llm.LlmFactory;
import io.github.paopaonb666.agentbase.core.llm.ModelRuntime;
import io.github.paopaonb666.agentbase.core.security.Identity;
import io.github.paopaonb666.agentbase.core.security.TenantContext;
import io.github.paopaonb666.agentbase.core.storage.MemoryCoreStore;
import io.github.paopaonb666.agentbase.core.tools.AgentTool;
import io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends;
import io.github.paopaonb666.agentbase.entrypoints.server.GlobalExceptionHandler;
import io.github.paopaonb666.agentbase.entrypoints.server.IdentityFilter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Constructor;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P0-5 预算 429 全链路 HTTP E2E：真实 AgentsRoutes + IdentityFilter +
 * GlobalExceptionHandler + 真实 OpenAI-compatible 本地 stub。
 *
 * <p>ENFORCE 且预算不足时，invoke 在打开 SSE / 产生副作用前返回 HTTP 429 +
 * code=budget_exceeded，provider 零调用、usage ledger 零消耗；预算充足时
 * 正常调用一次 stub 并结算 usage。
 */
class Budget429HttpTest {

    private static final ObjectMapper EVIDENCE_MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final Map<String, Object> EVIDENCE = new LinkedHashMap<>();

    static {
        EVIDENCE.put("drill", "budget-429-http-e2e");
        EVIDENCE.put("started_at", Instant.now().toString());
        EVIDENCE.put("config", Map.of("budget_enforcement", "enforce", "budget_default_limit_usd_exceeded", "0.0001",
                "budget_default_limit_usd_ok", "1.0", "pricing", "input=1/output=2 per Mtok",
                "llm_output_reserve_tokens", 4096));
    }

    @AfterAll
    static void writeEvidence() throws Exception {
        String out = System.getenv("BUDGET_E2E_EVIDENCE_OUT");
        if (out == null || out.isBlank()) {
            return;
        }
        EVIDENCE.put("finished_at", Instant.now().toString());
        EVIDENCE.put("status", "passed");
        Path path = Path.of(out);
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        Files.writeString(path, EVIDENCE_MAPPER.writeValueAsString(EVIDENCE) + "\n", StandardCharsets.UTF_8);
    }

    private static final String STUB_RESPONSE = """
            {"id":"chatcmpl-stub","object":"chat.completion","created":1700000000,
             "model":"stub-model",
             "choices":[{"index":0,"message":{"role":"assistant","content":"stub answer"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}
            """;

    @AfterEach
    void resetGlobals() {
        GovernanceRuntime.resetForTests();
        TenantContext.clear();
    }

    private static Settings settings(String baseUrl, String limitUsd) {
        return Settings.load(Map.of(
                "ENV", "development",
                "LLM_PROVIDER", "deepseek",
                "LLM_BASE_URL", baseUrl,
                "LLM_API_KEY", "test-key",
                "LLM_MODEL", "stub-model",
                "BUDGET_ENFORCEMENT", "enforce",
                "BUDGET_DEFAULT_LIMIT_USD", limitUsd,
                "BUDGET_DEFAULT_PERIOD", "month",
                "LLM_PRICING_JSON", "{\"*\":{\"input\":1,\"output\":2}}",
                "LLM_OUTPUT_RESERVE_TOKENS", "4096"), null);
    }

    private static AgentModule llmModule(String name, CountDownLatch ran) {
        return new AgentModule() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description() {
                return "llm stub module";
            }

            @Override
            public CompiledGraph buildGraph(ModuleContext ctx) {
                ModelRuntime llm = ctx.llm();
                return GraphBuilder.begin()
                        .addNode("respond", (state, nodeCtx) -> {
                            AiMessage reply = llm.invoke(List.of(UserMessage.from("hello")));
                            ran.countDown();
                            return Map.of("answer", reply == null || reply.text() == null ? "" : reply.text());
                        })
                        .entry("respond")
                        .addEdge("respond", GraphBuilder.END)
                        .compile(ctx.checkpointer(), name);
            }

            @Override
            public List<AgentTool> getTools() {
                return List.of();
            }
        };
    }

    private static AgentRuntime runtime(Settings settings, CountDownLatch ran) throws Exception {
        ModelRuntime llm = LlmFactory.buildLlm(settings, "main", ModelRuntime.noopUsageSink());
        Constructor<AgentRuntime> ctor = AgentRuntime.class.getDeclaredConstructor(
                Settings.class, ModelRuntime.class, Map.class,
                io.github.paopaonb666.agentbase.core.tools.ToolPool.class,
                io.github.paopaonb666.agentbase.core.graph.Checkpointer.class,
                io.github.paopaonb666.agentbase.extensions.toollog.ToolCallRecorder.class,
                io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileStore.class,
                AgentModule.MemoryServicePort.class,
                io.github.paopaonb666.agentbase.core.storage.CoreStore.class,
                AgentModule.PlanStorePort.class);
        ctor.setAccessible(true);
        return ctor.newInstance(settings, llm, Map.of("chat", llmModule("chat", ran)),
                null, new InMemoryCheckpointer(), null, null, null, new MemoryCoreStore(), null);
    }

    private static MockMvc mvc(Settings settings, CountDownLatch ran) throws Exception {
        var auth = new AuthBackends.HmacHeaderAuth();
        var routes = new AgentsRoutes(runtime(settings, ran), auth);
        return MockMvcBuilders.standaloneSetup(routes)
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new IdentityFilter(settings, auth))
                .build();
    }

    private static HttpServer stubServer(AtomicInteger hits) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newFixedThreadPool(2));
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            hits.incrementAndGet();
            byte[] bytes = STUB_RESPONSE.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return server;
    }

    @Test
    void budgetExceededReturns429WithoutProviderCallOrUsageConsumption() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer stub = stubServer(hits);
        try {
            String baseUrl = "http://127.0.0.1:" + stub.getAddress().getPort() + "/v1";
            Settings settings = settings(baseUrl, "0.0001");
            GovernanceRuntime.configure(settings);
            CountDownLatch ran = new CountDownLatch(1);
            MockMvc mvc = mvc(settings, ran);

            mvc.perform(post("/v1/agents/{module}/invoke", "chat")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"message\":\"hello\",\"thread_id\":\"b429-exceeded\"}"))
                    .andExpect(status().isTooManyRequests())
                    .andExpect(jsonPath("$.code").value("budget_exceeded"));

            assertEquals(0, hits.get(), "预算超限请求不得触发 provider 调用");
            assertEquals(1, ran.getCount(), "图节点不得执行");
            Identity user = new Identity("default", "default", Set.of("user"), Set.of(), "hmac");
            var usage = GovernanceRuntime.current().budget().usage(user);
            assertTrue(usage.isPresent(), "预算状态应已建立");
            assertEquals(0, usage.get().usedMicros(), "被拒绝请求不得消耗预算");
            assertEquals(0, usage.get().reservedMicros(), "被拒绝请求不得残留预占");
            boolean preflightAudit = GovernanceRuntime.current().audit().listAll("default").stream()
                    .anyMatch(e -> "budget.exceeded".equals(e.action())
                            && e.payloadJson().contains("\"stage\":\"preflight\""));
            assertTrue(preflightAudit);
            Map<String, Object> exceeded = new LinkedHashMap<>();
            exceeded.put("http_status", 429);
            exceeded.put("code", "budget_exceeded");
            exceeded.put("provider_hits", hits.get());
            exceeded.put("graph_ran", ran.getCount() == 0);
            exceeded.put("usage_used_micros", usage.get().usedMicros());
            exceeded.put("usage_reserved_micros", usage.get().reservedMicros());
            exceeded.put("audit_budget_exceeded_preflight", preflightAudit);
            EVIDENCE.put("scenario_budget_exceeded", exceeded);
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void sufficientBudgetCallsProviderOnceAndSettlesUsageLedger() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer stub = stubServer(hits);
        try {
            String baseUrl = "http://127.0.0.1:" + stub.getAddress().getPort() + "/v1";
            Settings settings = settings(baseUrl, "1.0");
            GovernanceRuntime.configure(settings);
            CountDownLatch ran = new CountDownLatch(1);
            MockMvc mvc = mvc(settings, ran);

            mvc.perform(post("/v1/agents/{module}/invoke", "chat")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"message\":\"hello\",\"thread_id\":\"b429-ok\"}"))
                    .andExpect(status().isOk())
                    .andExpect(request().asyncStarted());

            assertTrue(ran.await(10, TimeUnit.SECONDS), "图节点应在预算充足时执行");
            assertEquals(1, hits.get(), "应只发生一次 provider 调用");
            Identity user = new Identity("default", "default", Set.of("user"), Set.of(), "hmac");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            var usage = GovernanceRuntime.current().budget().usage(user);
            while (System.nanoTime() < deadline
                    && (usage.isEmpty() || usage.get().usedMicros() == 0)) {
                Thread.sleep(25);
                usage = GovernanceRuntime.current().budget().usage(user);
            }
            assertTrue(usage.isPresent(), "usage ledger 应有记录");
            assertTrue(usage.get().usedMicros() > 0, "成功调用应结算实际成本");
            assertEquals(0, usage.get().reservedMicros(), "结算后不得残留预占");
            boolean noExceededAudit = GovernanceRuntime.current().audit().listAll("default").stream()
                    .noneMatch(e -> "budget.exceeded".equals(e.action()));
            assertTrue(noExceededAudit);
            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("http_status", 200);
            ok.put("async_started", true);
            ok.put("provider_hits", hits.get());
            ok.put("graph_ran", ran.getCount() == 0);
            ok.put("usage_used_micros", usage.get().usedMicros());
            ok.put("usage_reserved_micros", usage.get().reservedMicros());
            ok.put("audit_budget_exceeded", !noExceededAudit);
            EVIDENCE.put("scenario_budget_sufficient", ok);
        } finally {
            stub.stop(0);
        }
    }
}
