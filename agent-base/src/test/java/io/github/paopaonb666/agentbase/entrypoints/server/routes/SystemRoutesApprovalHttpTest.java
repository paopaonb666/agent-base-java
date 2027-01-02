package io.github.paopaonb666.agentbase.entrypoints.server.routes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.approval.ApprovalRequest;
import io.github.paopaonb666.agentbase.core.approval.ApprovalStatus;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime;
import io.github.paopaonb666.agentbase.core.security.Identity;
import io.github.paopaonb666.agentbase.core.security.TenantContext;
import io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends;
import io.github.paopaonb666.agentbase.entrypoints.server.GlobalExceptionHandler;
import io.github.paopaonb666.agentbase.entrypoints.server.IdentityFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P0-2 路由级 HTTP E2E：/v1/runs/{run_id}/approvals 列表与决定。
 *
 * <p>覆盖属主/同租户 admin/operator 可见与可决定、跨用户/跨租户 404 掩蔽、
 * 非法 decision 422、重复决定/过期 409、未认证 401、无权限 403，以及
 * approval.decide 审计可查。身份走真实 {@link AuthBackends.ApiKeyAuth} +
 * {@link IdentityFilter}，异常走 {@link GlobalExceptionHandler}。
 */
class SystemRoutesApprovalHttpTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String API_KEYS = """
            {
              "owner": {"tenant_id": "t1", "user_id": "u1", "roles": ["user"]},
              "other": {"tenant_id": "t1", "user_id": "u2", "roles": ["user"]},
              "admin": {"tenant_id": "t1", "user_id": "admin1", "roles": ["admin"]},
              "operator": {"tenant_id": "t1", "user_id": "ops1", "roles": ["operator"]},
              "t2admin": {"tenant_id": "t2", "user_id": "u1", "roles": ["admin"]},
              "viewer": {"tenant_id": "t1", "user_id": "viewer1", "roles": ["viewer"]},
              "guest": {"tenant_id": "t1", "user_id": "guest1", "roles": ["guest"]}
            }
            """;

    @AfterEach
    void resetGlobals() {
        GovernanceRuntime.resetForTests();
        TenantContext.clear();
    }

    private static Settings apiKeySettings(int approvalTtlSeconds) {
        return Settings.load(Map.of(
                "ENV", "development",
                "AUTH_MODE", "api_key",
                "AUTH_API_KEYS", API_KEYS,
                "APPROVAL_TTL_SECONDS", String.valueOf(approvalTtlSeconds)), null);
    }

    private static Settings hmacSettings() {
        return Settings.load(Map.of(
                "ENV", "development",
                "MEMORY_AUTH_SECRET", "test-secret",
                "MEMORY_AUTH_REPLAY_WINDOW_SECONDS", "0"), null);
    }

    private static AgentRuntime runtime(Settings settings) throws Exception {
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
                io.github.paopaonb666.agentbase.core.run.RunStore.class);
        ctor.setAccessible(true);
        return ctor.newInstance(settings, null, Map.of(), null, null, null, null, null,
                null, null, null, null, null, null, null, null);
    }

    private static MockMvc apiKeyMvc(Settings settings) throws Exception {
        var auth = new AuthBackends.ApiKeyAuth(settings);
        var routes = new SystemRoutes(runtime(settings), auth);
        return MockMvcBuilders.standaloneSetup(routes)
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new IdentityFilter(settings, auth))
                .build();
    }

    private static MockMvc hmacMvc(Settings settings) throws Exception {
        var auth = new AuthBackends.HmacHeaderAuth();
        var routes = new SystemRoutes(runtime(settings), auth);
        return MockMvcBuilders.standaloneSetup(routes)
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new IdentityFilter(settings, auth))
                .build();
    }

    private static ApprovalRequest seedApproval(String tenant, String user, String runId,
                                                String callId, String tool, String args) {
        Identity owner = new Identity(tenant, user, Set.of("user"), Set.of(), "api_key");
        return GovernanceRuntime.current().approvals().request(
                owner, "chat:thread-" + runId, runId, callId, tool, args);
    }

    private static JsonNode body(MvcResult result) throws Exception {
        return MAPPER.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static String bearer(String key) {
        return "Bearer " + key;
    }

    @Test
    void listIsOwnerScopedAndPrivilegedSeeSameTenantOnly() throws Exception {
        Settings settings = apiKeySettings(600);
        GovernanceRuntime.configure(settings);
        MockMvc mvc = apiKeyMvc(settings);
        ApprovalRequest a1 = seedApproval("t1", "u1", "run1", "call1", "calculator", "{}");
        ApprovalRequest a2 = seedApproval("t1", "u2", "run1", "call2", "calculator", "{}");
        ApprovalRequest a3 = seedApproval("t2", "u1", "run1", "call3", "calculator", "{}");

        mvc.perform(get("/v1/runs/{runId}/approvals", "run1")
                        .header("Authorization", bearer("owner")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.run_id").value("run1"))
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.approvals[0].id").value(a1.id()));

        mvc.perform(get("/v1/runs/{runId}/approvals", "run1")
                        .header("Authorization", bearer("admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(2));

        mvc.perform(get("/v1/runs/{runId}/approvals", "run1")
                        .header("Authorization", bearer("operator")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(2));

        mvc.perform(get("/v1/runs/{runId}/approvals", "run1")
                        .header("Authorization", bearer("other")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.approvals[0].id").value(a2.id()));

        mvc.perform(get("/v1/runs/{runId}/approvals", "run1")
                        .header("Authorization", bearer("t2admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.approvals[0].id").value(a3.id()));

        mvc.perform(get("/v1/runs/{runId}/approvals", "run1")
                        .header("Authorization", bearer("viewer")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(0));

        mvc.perform(get("/v1/runs/{runId}/approvals", "run1")
                        .header("Authorization", bearer("guest")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("forbidden"));
    }

    @Test
    void unauthenticatedRequestsRejectedWith401() throws Exception {
        Settings settings = hmacSettings();
        GovernanceRuntime.configure(settings);
        MockMvc mvc = hmacMvc(settings);
        ApprovalRequest a1 = seedApproval("default", "u1", "run-h", "call-h", "calculator", "{}");

        mvc.perform(get("/v1/runs/{runId}/approvals", "run-h"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthorized"));

        mvc.perform(post("/v1/runs/{runId}/approvals/{callId}", "run-h", "call-h")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"approve\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthorized"));

        String sig = AuthBackends.HmacHeaderAuth.hmacSha256Hex("test-secret", "u1");
        mvc.perform(get("/v1/runs/{runId}/approvals", "run-h")
                        .header("X-User-Id", "u1")
                        .header("X-User-Sig", sig))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.approvals[0].id").value(a1.id()));
    }

    @Test
    void ownerApprovesAndRejectsWithCommentAndAuditTrail() throws Exception {
        Settings settings = apiKeySettings(600);
        GovernanceRuntime.configure(settings);
        MockMvc mvc = apiKeyMvc(settings);
        ApprovalRequest a1 = seedApproval("t1", "u1", "run2", "call1", "calculator", "{}");
        ApprovalRequest a2 = seedApproval("t1", "u1", "run2", "call2", "calculator", "{}");

        mvc.perform(post("/v1/runs/{runId}/approvals/{callId}", "run2", "call1")
                        .header("Authorization", bearer("owner"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"approve\",\"comment\":\"ok to run\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.approval.id").value(a1.id()))
                .andExpect(jsonPath("$.approval.status").value("APPROVED"))
                .andExpect(jsonPath("$.approval.decidedBy").value("u1"));

        mvc.perform(post("/v1/runs/{runId}/approvals/{callId}", "run2", "call2")
                        .header("Authorization", bearer("owner"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"reject\",\"comment\":\"not now\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.approval.id").value(a2.id()))
                .andExpect(jsonPath("$.approval.status").value("REJECTED"))
                .andExpect(jsonPath("$.approval.decidedBy").value("u1"));

        var service = GovernanceRuntime.current().approvals();
        assertTrue(service.findApproved("run2", "call1").isPresent());
        assertTrue(service.findApproved("run2", "call2").isEmpty());
        assertEquals(ApprovalStatus.APPROVED, service.findByRunCall("run2", "call1").orElseThrow().status());
        assertEquals(ApprovalStatus.REJECTED, service.findByRunCall("run2", "call2").orElseThrow().status());

        MvcResult auditResult = mvc.perform(get("/v1/audit/events")
                        .param("limit", "50")
                        .header("Authorization", bearer("admin")))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode events = body(auditResult).get("events");
        int decideEvents = 0;
        boolean sawApprove = false;
        boolean sawReject = false;
        for (JsonNode event : events) {
            if (!"approval.decide".equals(event.path("action").asText())) {
                continue;
            }
            decideEvents++;
            if (a1.id().equals(event.path("resourceId").asText())
                    && event.path("payloadJson").asText().contains("\"decision\":\"APPROVED\"")
                    && event.path("payloadJson").asText().contains("\"run_id\":\"run2\"")) {
                sawApprove = true;
            }
            if (a2.id().equals(event.path("resourceId").asText())
                    && event.path("payloadJson").asText().contains("\"decision\":\"REJECTED\"")) {
                sawReject = true;
            }
        }
        assertEquals(2, decideEvents);
        assertTrue(sawApprove);
        assertTrue(sawReject);
        assertTrue(GovernanceRuntime.current().audit().verify("t1"));
    }

    @Test
    void invalidDecisionIs422AndDuplicateDecisionIs409() throws Exception {
        Settings settings = apiKeySettings(600);
        GovernanceRuntime.configure(settings);
        MockMvc mvc = apiKeyMvc(settings);
        ApprovalRequest a1 = seedApproval("t1", "u1", "run3", "call1", "calculator", "{}");

        mvc.perform(post("/v1/runs/{runId}/approvals/{callId}", "run3", "call1")
                        .header("Authorization", bearer("owner"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"maybe\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("validation"));
        assertEquals(ApprovalStatus.PENDING,
                GovernanceRuntime.current().approvals().findByRunCall("run3", "call1").orElseThrow().status());

        mvc.perform(post("/v1/runs/{runId}/approvals/{callId}", "run3", "call1")
                        .header("Authorization", bearer("owner"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"approve\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.approval.status").value("APPROVED"));

        mvc.perform(post("/v1/runs/{runId}/approvals/{callId}", "run3", "call1")
                        .header("Authorization", bearer("owner"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"approve\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("run_conflict"));

        mvc.perform(post("/v1/runs/{runId}/approvals/{callId}", "run3", "call1")
                        .header("Authorization", bearer("owner"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"reject\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("run_conflict"));

        assertEquals(ApprovalStatus.APPROVED,
                GovernanceRuntime.current().approvals().findByRunCall("run3", "call1").orElseThrow().status());
        long decideEvents = GovernanceRuntime.current().audit().listAll("t1").stream()
                .filter(e -> "approval.decide".equals(e.action()) && a1.id().equals(e.resourceId()))
                .count();
        assertEquals(1, decideEvents);
    }

    @Test
    void expiredApprovalIsRejectedWith409AndNeverApproved() throws Exception {
        Settings settings = apiKeySettings(1);
        GovernanceRuntime.configure(settings);
        MockMvc mvc = apiKeyMvc(settings);
        ApprovalRequest a1 = seedApproval("t1", "u1", "run4", "call1", "calculator", "{}");
        Thread.sleep(1200L);

        mvc.perform(post("/v1/runs/{runId}/approvals/{callId}", "run4", "call1")
                        .header("Authorization", bearer("owner"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"approve\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("run_conflict"));

        var service = GovernanceRuntime.current().approvals();
        assertEquals(ApprovalStatus.EXPIRED, service.findByRunCall("run4", "call1").orElseThrow().status());
        assertTrue(service.findApproved("run4", "call1").isEmpty());
        assertTrue(GovernanceRuntime.current().audit().listAll("t1").stream()
                .anyMatch(e -> "approval.decide".equals(e.action())
                        && a1.id().equals(e.resourceId())
                        && e.payloadJson().contains("\"decision\":\"EXPIRED\"")));
    }

    @Test
    void crossUserAndCrossTenantMaskedAs404WhileSameTenantPrivilegedAllowed() throws Exception {
        Settings settings = apiKeySettings(600);
        GovernanceRuntime.configure(settings);
        MockMvc mvc = apiKeyMvc(settings);
        ApprovalRequest a1 = seedApproval("t1", "u1", "run5", "call1", "calculator", "{}");
        ApprovalRequest a2 = seedApproval("t1", "u1", "run5", "call2", "calculator", "{}");
        ApprovalRequest a3 = seedApproval("t1", "u1", "run5", "call3", "calculator", "{}");
        ApprovalRequest a4 = seedApproval("t1", "u1", "run5", "call4", "calculator", "{}");

        mvc.perform(post("/v1/runs/{runId}/approvals/{callId}", "run5", "call1")
                        .header("Authorization", bearer("other"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"approve\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"));

        mvc.perform(post("/v1/runs/{runId}/approvals/{callId}", "run5", "call2")
                        .header("Authorization", bearer("t2admin"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"approve\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"));

        mvc.perform(post("/v1/runs/{runId}/approvals/{callId}", "run5", "missing")
                        .header("Authorization", bearer("owner"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"approve\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"));

        mvc.perform(post("/v1/runs/{runId}/approvals/{callId}", "run5", "call3")
                        .header("Authorization", bearer("admin"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"approve\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.approval.status").value("APPROVED"))
                .andExpect(jsonPath("$.approval.decidedBy").value("admin1"));

        mvc.perform(post("/v1/runs/{runId}/approvals/{callId}", "run5", "call4")
                        .header("Authorization", bearer("operator"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"reject\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.approval.status").value("REJECTED"))
                .andExpect(jsonPath("$.approval.decidedBy").value("ops1"));

        mvc.perform(post("/v1/runs/{runId}/approvals/{callId}", "run5", "call1")
                        .header("Authorization", bearer("viewer"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"approve\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("forbidden"));

        var service = GovernanceRuntime.current().approvals();
        assertEquals(ApprovalStatus.PENDING, service.findByRunCall("run5", "call1").orElseThrow().status());
        assertEquals(ApprovalStatus.PENDING, service.findByRunCall("run5", "call2").orElseThrow().status());
        assertNotNull(service.findByRunCall("run5", "call3").orElseThrow().decidedAt());
        assertFalse(service.findApproved("run5", "call2").isPresent());
        List<String> decidedActors = GovernanceRuntime.current().audit().listAll("t1").stream()
                .filter(e -> "approval.decide".equals(e.action()))
                .map(e -> e.actorUserId() + ":" + e.resourceId())
                .toList();
        assertTrue(decidedActors.contains("admin1:" + a3.id()));
        assertTrue(decidedActors.contains("ops1:" + a4.id()));
        assertFalse(decidedActors.contains("u2:" + a1.id()));
        assertFalse(decidedActors.contains("u1:" + a2.id()));
    }
}
