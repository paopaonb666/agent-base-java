package io.github.paopaonb666.agentbase.entrypoints.server.routes;

import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.InMemoryCheckpointer;
import io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends;
import io.github.paopaonb666.agentbase.entrypoints.server.ErrorCode;
import io.github.paopaonb666.agentbase.entrypoints.server.HttpError;
import io.github.paopaonb666.agentbase.extensions.scheduler.Scheduler;
import io.github.paopaonb666.agentbase.extensions.scheduler.SchedulerHolder;
import io.github.paopaonb666.agentbase.extensions.scheduler.SchedulerJob;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 事件触发端点（ADR-007）：503/404/200/422、鉴权优先、/health scheduler
 * 组件——对应 Python {@code tests/test_scheduler.py} 的 HTTP 触发用例。
 */
class TriggersRoutesTest {

    private static final AuthBackends.AuthBackend PASS_THROUGH_AUTH =
            (userId, sig, ts, nonce, settings) ->
                    userId == null || userId.isEmpty() ? "default" : userId;

    private static AgentRuntime runtime() throws Exception {
        Settings settings = Settings.load(Map.of(
                "ENV", "development", "LLM_API_KEY", "sk-test"), null);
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
        return ctor.newInstance(settings, null, Map.of(), null, new InMemoryCheckpointer(),
                null, null, null, null, null);
    }

    private static TriggersRoutes routes(AgentRuntime runtime, SchedulerHolder holder) {
        return new TriggersRoutes(runtime, PASS_THROUGH_AUTH, holder);
    }

    private static Scheduler scheduler(AgentRuntime runtime) {
        return new Scheduler(runtime, List.of(new SchedulerJob(
                "tick", "noop", Map.of("every_seconds", 3600), Map.of())));
    }

    @Test
    void disabledSchedulerReturns503() throws Exception {
        AgentRuntime rt = runtime();
        HttpError nullHolder = assertThrows(HttpError.class,
                () -> routes(rt, null).triggerJob("anything", null, null, null, null));
        assertEquals(503, nullHolder.status());
        assertEquals(ErrorCode.MODULE_UNAVAILABLE, nullHolder.code());

        HttpError nullScheduler = assertThrows(HttpError.class,
                () -> routes(rt, new SchedulerHolder(null))
                        .triggerJob("anything", null, null, null, null));
        assertEquals(503, nullScheduler.status());
    }

    @Test
    void unknownJobReturns404WithDeclaredNames() throws Exception {
        AgentRuntime rt = runtime();
        Scheduler sched = scheduler(rt);
        HttpError error = assertThrows(HttpError.class,
                () -> routes(rt, new SchedulerHolder(sched))
                        .triggerJob("nope", null, null, null, null));
        assertEquals(404, error.status());
        assertEquals(ErrorCode.NOT_FOUND, error.code());
        assertTrue(error.getMessage().contains("nope"));
        assertTrue(error.getMessage().contains("tick"));
    }

    @Test
    void knownJobReturnsScheduledAndHealthReports() throws Exception {
        AgentRuntime rt = runtime();
        Scheduler sched = scheduler(rt);
        sched.start();
        try {
            Map<String, Object> body = routes(rt, new SchedulerHolder(sched))
                    .triggerJob("tick", null, null, null, null);
            assertEquals(Map.of("triggered", "tick", "status", "scheduled"), body);
            SystemRoutes system = new SystemRoutes(rt, PASS_THROUGH_AUTH,
                    new SchedulerHolder(sched));
            @SuppressWarnings("unchecked")
            Map<String, String> components = (Map<String, String>) system.health().get("components");
            assertEquals("ok", components.get("scheduler"));
        } finally {
            sched.stop();
        }
    }

    @Test
    void healthOmitsSchedulerComponentWhenDisabled() throws Exception {
        AgentRuntime rt = runtime();
        SystemRoutes system = new SystemRoutes(rt, PASS_THROUGH_AUTH, new SchedulerHolder(null));
        @SuppressWarnings("unchecked")
        Map<String, String> components = (Map<String, String>) system.health().get("components");
        assertFalse(components.containsKey("scheduler"));
        // 两参旧构造器（测试/旧装配）同样无 scheduler 组件。
        SystemRoutes legacy = new SystemRoutes(rt, PASS_THROUGH_AUTH);
        @SuppressWarnings("unchecked")
        Map<String, String> legacyComponents =
                (Map<String, String>) legacy.health().get("components");
        assertFalse(legacyComponents.containsKey("scheduler"));
    }

    @Test
    void invalidJobNameReturns422() throws Exception {
        AgentRuntime rt = runtime();
        Scheduler sched = scheduler(rt);
        TriggersRoutes routes = routes(rt, new SchedulerHolder(sched));
        HttpError upper = assertThrows(HttpError.class,
                () -> routes.triggerJob("Bad", null, null, null, null));
        assertEquals(422, upper.status());
        assertEquals(ErrorCode.VALIDATION, upper.code());
        String tooLong = "a".repeat(65);
        HttpError longName = assertThrows(HttpError.class,
                () -> routes.triggerJob(tooLong, null, null, null, null));
        assertEquals(422, longName.status());
    }

    @Test
    void authRunsBeforeValidation() throws Exception {
        AgentRuntime rt = runtime();
        AuthBackends.AuthBackend denying = (userId, sig, ts, nonce, settings) -> {
            throw new HttpError(401, ErrorCode.UNAUTHORIZED, "unauthorized");
        };
        TriggersRoutes routes = new TriggersRoutes(rt, denying, new SchedulerHolder(null));
        HttpError error = assertThrows(HttpError.class,
                () -> routes.triggerJob("Bad", null, null, null, null));
        assertEquals(401, error.status());
    }
}
