package io.github.paopaonb666.agentbase.entrypoints.server;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.core.Ordered;

import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;

import jakarta.servlet.DispatcherType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Wave 3 过滤器注册顺序与内嵌 worker 开关。 */
class ServerConfigurationWave3Test {

    @Test
    void filterOrdersAreStableAndMetricsCoversAsync() {
        Settings s = Settings.load(Map.of("ENV", "development"), null);
        ServerConfiguration config = new ServerConfiguration();
        AgentRuntime runtime = Mockito.mock(AgentRuntime.class);
        assertEquals(Ordered.HIGHEST_PRECEDENCE, config.requestIdFilter(s).getOrder());
        assertEquals(Ordered.HIGHEST_PRECEDENCE + 1, config.bodyLimitFilter().getOrder());
        assertEquals(Ordered.HIGHEST_PRECEDENCE + 2, config.rateLimitFilter(s, runtime).getOrder());
        assertEquals(Ordered.HIGHEST_PRECEDENCE + 3, config.idempotencyFilter(s, runtime).getOrder());
        var metrics = config.metricsFilter(s);
        assertEquals(Ordered.HIGHEST_PRECEDENCE + 4, metrics.getOrder());
        assertTrue(metrics.determineDispatcherTypes().contains(DispatcherType.REQUEST));
        assertTrue(metrics.determineDispatcherTypes().contains(DispatcherType.ASYNC));
    }

    @Test
    void taskWorkerBeanIsAbsentWhenQueueDisabledOrEmbeddedOff() {
        Settings s = Settings.load(Map.of("ENV", "development"), null);
        AgentRuntime runtime = Mockito.mock(AgentRuntime.class);
        Mockito.when(runtime.taskQueue()).thenReturn(null);
        assertNull(new ServerConfiguration().taskWorker(s, runtime));

        s.taskQueue.embeddedWorker = false;
        assertNull(new ServerConfiguration().taskWorker(s, runtime));
    }
}
