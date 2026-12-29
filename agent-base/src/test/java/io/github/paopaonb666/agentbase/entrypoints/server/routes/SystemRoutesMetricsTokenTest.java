package io.github.paopaonb666.agentbase.entrypoints.server.routes;

import java.lang.reflect.Constructor;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends;
import io.github.paopaonb666.agentbase.entrypoints.server.HttpError;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** WP4：/metrics 的 METRICS_TOKEN Bearer 鉴权。 */
class SystemRoutesMetricsTokenTest {

    private static AgentRuntime runtime(Settings settings) throws Exception {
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
        return ctor.newInstance(settings, null, Map.of(), null, null, null, null, null, null, null);
    }

    @Test
    void metricsTokenRequiresMatchingBearer() throws Exception {
        Settings s = Settings.load(Map.of("ENV", "development", "METRICS_TOKEN", "tok-1"), null);
        SystemRoutes routes = new SystemRoutes(runtime(s), new AuthBackends.HmacHeaderAuth());
        HttpError missing = assertThrows(HttpError.class, () -> routes.metrics(null));
        assertEquals(401, missing.status());
        HttpError wrong = assertThrows(HttpError.class, () -> routes.metrics("Bearer nope"));
        assertEquals(401, wrong.status());
        ResponseEntity<String> ok = routes.metrics("Bearer tok-1");
        assertEquals(200, ok.getStatusCode().value());
        assertTrue(ok.getBody().contains("http_requests_total") || ok.getBody().contains("agent_embedding"));
        // 无参形态保持内部/测试直调兼容。
        assertEquals(200, routes.metrics().getStatusCode().value());
    }

    @Test
    void emptyTokenLeavesMetricsOpen() throws Exception {
        Settings s = Settings.load(Map.of("ENV", "development"), null);
        SystemRoutes routes = new SystemRoutes(runtime(s), new AuthBackends.HmacHeaderAuth());
        assertEquals(200, routes.metrics(null).getStatusCode().value());
        assertEquals(200, routes.metrics("Bearer anything").getStatusCode().value());
    }
}
