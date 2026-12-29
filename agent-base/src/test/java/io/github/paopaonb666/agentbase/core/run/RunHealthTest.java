package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends;
import io.github.paopaonb666.agentbase.entrypoints.server.routes.SystemRoutes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W3 RunHealth：run_worker/run_outbox/run_lease 组件与 metrics。 */
class RunHealthTest {

    @BeforeEach
    void setUp() {
        RunHealth.reset();
    }

    @AfterEach
    void tearDown() {
        RunHealth.reset();
    }

    @Test
    void componentsAbsentWhenEngineInactive() {
        assertFalse(RunHealth.active());
        assertTrue(RunHealth.healthComponents().isEmpty());
        assertNull(RunHealth.lastMaintenanceAt());
        String metrics = RunHealth.renderMetrics();
        assertTrue(metrics.contains("run_outbox_pending 0"));
        assertTrue(metrics.contains("run_lease_expired_gauge 0"));
    }

    @Test
    void componentsReflectOutboxDeadOldestAndExpiredLease() {
        RunHealth.configure(true, true, true, 15_000L, 1_000L, 15_000L);
        RunHealth.recordMaintenance(2);
        RunHealth.recordRelay(5, 0, 0, 10, 0);
        RunHealth.recordConsumerActivity();
        Map<String, String> healthy = RunHealth.healthComponents();
        assertEquals("ok", healthy.get("run_worker"));
        assertEquals("ok", healthy.get("run_outbox"));
        assertEquals("degraded", healthy.get("run_lease"));
        assertEquals("ok", healthy.get("run_worker"));
        assertTrue(RunHealth.lastMaintenanceAt() != null);

        RunHealth.recordRelay(5, 1, 0, 61, 3);
        Map<String, String> degraded = RunHealth.healthComponents();
        assertEquals("degraded", degraded.get("run_outbox"));
        String metrics = RunHealth.renderMetrics();
        assertTrue(metrics.contains("run_outbox_pending 5"));
        assertTrue(metrics.contains("run_outbox_dead_total 1"));
        assertTrue(metrics.contains("run_outbox_publish_failures_total 3"));
        assertTrue(metrics.contains("run_outbox_oldest_pending_seconds 61"));
        assertTrue(metrics.contains("run_lease_expired_gauge 2"));
        assertTrue(metrics.contains("run_maintenance_rounds_total 1"));
    }

    @Test
    void systemRoutesExposeRunComponentsAndMetricsWhenEngineActive() {
        RunHealth.configure(true, true, false, 15_000L, 1_000L, 15_000L);
        RunHealth.recordMaintenance(0);
        RunHealth.recordRelay(2, 0, 1, 5, 0);
        Settings settings = Settings.load(Map.of("ENV", "development"), null);
        AgentRuntime runtime = Mockito.mock(AgentRuntime.class);
        Mockito.when(runtime.settings()).thenReturn(settings);
        SystemRoutes routes = new SystemRoutes(runtime, new AuthBackends.HmacHeaderAuth());
        Map<String, Object> health = routes.health();
        @SuppressWarnings("unchecked")
        Map<String, String> components = (Map<String, String>) health.get("components");
        assertEquals("ok", components.get("run_worker"));
        assertEquals("ok", components.get("run_outbox"));
        assertEquals("ok", components.get("run_lease"));
        String metrics = routes.metrics().getBody();
        assertTrue(metrics.contains("run_outbox_pending 2"));
        assertTrue(metrics.contains("run_outbox_inflight 1"));
    }
}
