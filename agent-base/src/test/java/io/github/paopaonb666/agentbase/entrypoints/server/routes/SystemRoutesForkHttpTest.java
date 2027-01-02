package io.github.paopaonb666.agentbase.entrypoints.server.routes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime;
import io.github.paopaonb666.agentbase.core.run.MemoryRunStore;
import io.github.paopaonb666.agentbase.core.run.NewRunRequest;
import io.github.paopaonb666.agentbase.core.run.RunInput;
import io.github.paopaonb666.agentbase.core.run.RunKind;
import io.github.paopaonb666.agentbase.core.run.RunRecord;
import io.github.paopaonb666.agentbase.core.run.RunService;
import io.github.paopaonb666.agentbase.core.run.RunStore;
import io.github.paopaonb666.agentbase.core.security.TenantContext;
import io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends;
import io.github.paopaonb666.agentbase.entrypoints.server.GlobalExceptionHandler;
import io.github.paopaonb666.agentbase.entrypoints.server.IdentityFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P0-2 路由级 HTTP E2E：POST /v1/runs/{run_id}/fork（recorded/live）。
 *
 * <p>覆盖 recorded 生成真实 queued run 并可被 claim、run.create + replay.fork
 * 审计链、live 克隆输入/线程关系与原 run 关联、默认 mode=recorded、非法
 * mode 422、跨用户/跨租户 404 掩蔽、run store 未启用 503、未认证 401 与
 * 无权限 403。身份走真实 ApiKeyAuth + IdentityFilter。
 */
class SystemRoutesForkHttpTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String API_KEYS = """
            {
              "owner": {"tenant_id": "t1", "user_id": "u1", "roles": ["user"]},
              "other": {"tenant_id": "t1", "user_id": "u2", "roles": ["user"]},
              "t1admin": {"tenant_id": "t1", "user_id": "admin1", "roles": ["admin"]},
              "t2admin": {"tenant_id": "t2", "user_id": "u1", "roles": ["admin"]},
              "viewer": {"tenant_id": "t1", "user_id": "viewer1", "roles": ["viewer"]},
              "guest": {"tenant_id": "t1", "user_id": "guest1", "roles": ["guest"]}
            }
            """;

    private Settings settings;
    private MemoryRunStore store;
    private RunService runs;

    @AfterEach
    void resetGlobals() {
        GovernanceRuntime.resetForTests();
        TenantContext.clear();
    }

    @BeforeEach
    void seedOriginalRun() {
        settings = Settings.load(Map.of(
                "ENV", "development",
                "AUTH_MODE", "api_key",
                "AUTH_API_KEYS", API_KEYS,
                "RUN_MAX_ACTIVE_PER_USER", "50"), null);
        GovernanceRuntime.configure(settings);
        store = new MemoryRunStore();
        runs = new RunService(store, settings);
        RunRecord original = runs.createRun(
                new NewRunRequest("run_orig", "u1", "chat", "chat", "chat:t1",
                        RunKind.INVOKE, "chat", "main", null, "t1", "", "", ""),
                new RunInput("run_orig", "原始问题", List.of("att-1"), "node-1", false));
        assertEquals("queued", original.status().wire());
    }

    private static AgentRuntime runtime(Settings settings, RunStore runStore) throws Exception {
        Constructor<AgentRuntime> ctor = AgentRuntime.class.getDeclaredConstructor(
                Settings.class,
                io.github.paopaonb666.agentbase.core.llm.ModelRuntime.class,
                Map.class,
                io.github.paopaonb666.agentbase.core.tools.ToolPool.class,
                io.github.paopaonb666.agentbase.core.graph.Checkpointer.class,
                io.github.paopaonb666.agentbase.extensions.toollog.ToolCallRecorder.class,
                io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileStore.class,
                AgentModule.MemoryServicePort.class,
                io.github.paopaonb666.agentbase.core.storage.CoreStore.class,
                AgentModule.PlanStorePort.class,
                io.github.paopaonb666.agentbase.toolkit.mcp.McpSources.McpAssembly.class,
                io.github.paopaonb666.agentbase.core.graph.CompactionService.class,
                io.github.paopaonb666.agentbase.extensions.redissvc.RedisService.class,
                io.github.paopaonb666.agentbase.extensions.logqueue.LogQueueForwarder.class,
                io.github.paopaonb666.agentbase.extensions.taskqueue.TaskQueue.class,
                RunStore.class);
        ctor.setAccessible(true);
        return ctor.newInstance(settings, null, Map.of(), null, null, null, null, null,
                null, null, null, null, null, null, null, runStore);
    }

    private static MockMvc mvc(Settings settings, RunStore runStore) throws Exception {
        var auth = new AuthBackends.ApiKeyAuth(settings);
        var routes = new SystemRoutes(runtime(settings, runStore), auth);
        return MockMvcBuilders.standaloneSetup(routes)
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new IdentityFilter(settings, auth))
                .build();
    }

    private static MockMvc mvcWithoutFilter(Settings settings, RunStore runStore) throws Exception {
        var auth = new AuthBackends.ApiKeyAuth(settings);
        var routes = new SystemRoutes(runtime(settings, runStore), auth);
        return MockMvcBuilders.standaloneSetup(routes)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    private static JsonNode body(MvcResult result) throws Exception {
        return MAPPER.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static String bearer(String key) {
        return "Bearer " + key;
    }

    private static long auditCount(String tenant, String action, String resourceId) {
        return GovernanceRuntime.current().audit().listAll(tenant).stream()
                .filter(e -> action.equals(e.action())
                        && (resourceId == null || resourceId.equals(e.resourceId())))
                .count();
    }

    @Test
    void recordedForkCreatesClaimableQueuedRunWithAuditAndReplayBundle() throws Exception {
        MvcResult result = mvc(settings, store).perform(post("/v1/runs/{runId}/fork", "run_orig")
                        .header("Authorization", bearer("owner"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"recorded\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.forked_from").value("run_orig"))
                .andExpect(jsonPath("$.mode").value("recorded"))
                .andExpect(jsonPath("$.tenant_id").value("t1"))
                .andExpect(jsonPath("$.status").value("queued"))
                .andExpect(jsonPath("$.side_effects").value("recorded-run-created"))
                .andReturn();
        JsonNode json = body(result);
        String newRunId = json.get("run_id").asText();
        assertFalse(newRunId.isBlank());
        assertFalse("run_orig".equals(newRunId));
        assertTrue(json.get("thread_id").asText().startsWith("chat:fork-"));
        assertEquals("chat:fork-" + newRunId.substring(newRunId.length() - 12), json.get("thread_id").asText());

        RunRecord forked = store.findRun(newRunId).orElseThrow();
        assertEquals("queued", forked.status().wire());
        assertEquals("u1", forked.userId());
        assertEquals("t1", forked.tenantId());
        assertEquals("chat", forked.module());
        assertEquals("chat", forked.graphModule());
        assertEquals("run_orig", forked.parentRunId());
        assertEquals("run_orig", forked.rootRunId());
        assertEquals("chat:fork-" + newRunId.substring(newRunId.length() - 12), forked.threadId());

        RunInput input = store.findRunInput(newRunId).orElseThrow();
        assertEquals("原始问题", input.message());
        assertEquals(List.of("att-1"), input.attachments());
        assertEquals("node-1", input.parentNodeId());
        assertFalse(input.regenerate());

        var claim = runs.claim(newRunId, "worker-1");
        assertNotNull(claim);
        assertEquals("running", claim.run().status().wire());

        assertTrue(GovernanceRuntime.current().audit().verify("t1"));
        assertEquals(1, auditCount("t1", "run.create", newRunId));
        assertEquals(1, auditCount("t1", "replay.fork", newRunId));
        assertTrue(GovernanceRuntime.current().audit().listAll("t1").stream()
                .anyMatch(e -> "replay.fork".equals(e.action())
                        && newRunId.equals(e.resourceId())
                        && e.payloadJson().contains("\"forked_from\":\"run_orig\"")
                        && e.payloadJson().contains("\"mode\":\"recorded\"")));

        mvc(settings, store).perform(get("/v1/runs/{runId}/replay", newRunId)
                        .header("Authorization", bearer("owner")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.run_id").value(newRunId))
                .andExpect(jsonPath("$.recorded_fork_supported").value(true));
    }

    @Test
    void defaultModeIsRecordedWhenModeOmitted() throws Exception {
        MvcResult result = mvc(settings, store).perform(post("/v1/runs/{runId}/fork", "run_orig")
                        .header("Authorization", bearer("owner"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("recorded"))
                .andExpect(jsonPath("$.status").value("queued"))
                .andExpect(jsonPath("$.side_effects").value("recorded-run-created"))
                .andReturn();
        String newRunId = body(result).get("run_id").asText();
        assertTrue(store.findRun(newRunId).isPresent());
    }

    @Test
    void liveForkClonesInputThreadRelationAndAudit() throws Exception {
        MvcResult result = mvc(settings, store).perform(post("/v1/runs/{runId}/fork", "run_orig")
                        .header("Authorization", bearer("owner"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"live\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.forked_from").value("run_orig"))
                .andExpect(jsonPath("$.mode").value("live"))
                .andExpect(jsonPath("$.tenant_id").value("t1"))
                .andExpect(jsonPath("$.status").value("queued"))
                .andExpect(jsonPath("$.side_effects").value("live-run-created"))
                .andReturn();
        String newRunId = body(result).get("run_id").asText();

        RunRecord forked = store.findRun(newRunId).orElseThrow();
        assertEquals("queued", forked.status().wire());
        assertEquals("u1", forked.userId());
        assertEquals("t1", forked.tenantId());
        assertEquals("run_orig", forked.parentRunId());
        assertEquals("run_orig", forked.rootRunId());
        assertEquals("chat:fork-" + newRunId.substring(newRunId.length() - 12), forked.threadId());

        RunInput input = store.findRunInput(newRunId).orElseThrow();
        assertEquals("原始问题", input.message());
        assertEquals(List.of("att-1"), input.attachments());
        assertEquals("node-1", input.parentNodeId());
        assertFalse(input.regenerate());

        assertNotNull(runs.claim(newRunId, "worker-2"));
        assertTrue(GovernanceRuntime.current().audit().verify("t1"));
        assertEquals(1, auditCount("t1", "run.create", newRunId));
        assertEquals(1, auditCount("t1", "replay.fork", newRunId));
        assertTrue(GovernanceRuntime.current().audit().listAll("t1").stream()
                .anyMatch(e -> "replay.fork".equals(e.action())
                        && newRunId.equals(e.resourceId())
                        && e.payloadJson().contains("\"forked_from\":\"run_orig\"")
                        && e.payloadJson().contains("\"mode\":\"live\"")));
    }

    @Test
    void liveForkAllowsMessageOverrideAndKeepsClonedInputMetadata() throws Exception {
        MvcResult result = mvc(settings, store).perform(post("/v1/runs/{runId}/fork", "run_orig")
                        .header("Authorization", bearer("owner"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"live\",\"message\":\"新的问题\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("live"))
                .andReturn();
        String newRunId = body(result).get("run_id").asText();
        RunInput input = store.findRunInput(newRunId).orElseThrow();
        assertEquals("新的问题", input.message());
        assertEquals(List.of("att-1"), input.attachments());
        assertEquals("node-1", input.parentNodeId());
    }

    @Test
    void invalidModeReturns422WithoutSideEffects() throws Exception {
        mvc(settings, store).perform(post("/v1/runs/{runId}/fork", "run_orig")
                        .header("Authorization", bearer("owner"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"rewind\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("validation"));
        assertEquals(0, auditCount("t1", "replay.fork", null));
        assertEquals(1, auditCount("t1", "run.create", null));
    }

    @Test
    void crossUserAndCrossTenantAndMissingRunMaskedAs404() throws Exception {
        mvc(settings, store).perform(post("/v1/runs/{runId}/fork", "run_orig")
                        .header("Authorization", bearer("other"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"recorded\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"));

        mvc(settings, store).perform(post("/v1/runs/{runId}/fork", "run_orig")
                        .header("Authorization", bearer("t2admin"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"recorded\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"));

        mvc(settings, store).perform(post("/v1/runs/{runId}/fork", "run_orig")
                        .header("Authorization", bearer("t1admin"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"live\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"));

        mvc(settings, store).perform(post("/v1/runs/{runId}/fork", "run_missing")
                        .header("Authorization", bearer("owner"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"recorded\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"));

        mvc(settings, store).perform(get("/v1/runs/{runId}/replay", "run_orig")
                        .header("Authorization", bearer("t2admin")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"));

        assertEquals(0, auditCount("t1", "replay.fork", null));
        assertEquals(1, auditCount("t1", "run.create", null));
        assertEquals(0, auditCount("t2", "replay.fork", null));
        assertEquals(0, auditCount("t2", "run.create", null));
        assertEquals(1, store.listRunsByThread("chat:t1").size());
    }

    @Test
    void runStoreDisabledReturns503() throws Exception {
        MockMvc noStore = mvc(settings, null);
        noStore.perform(post("/v1/runs/{runId}/fork", "run_orig")
                        .header("Authorization", bearer("owner"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"recorded\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("module_unavailable"));
        noStore.perform(get("/v1/runs/{runId}/replay", "run_orig")
                        .header("Authorization", bearer("owner")))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("module_unavailable"));
    }

    @Test
    void unauthorizedAndForbiddenRequestsRejected() throws Exception {
        mvc(settings, store).perform(post("/v1/runs/{runId}/fork", "run_orig")
                        .header("Authorization", bearer("viewer"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"recorded\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("forbidden"));

        mvc(settings, store).perform(post("/v1/runs/{runId}/fork", "run_orig")
                        .header("Authorization", bearer("guest"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"recorded\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("forbidden"));

        mvcWithoutFilter(settings, store).perform(post("/v1/runs/{runId}/fork", "run_orig")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"recorded\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthorized"));
    }
}
