package io.github.paopaonb666.agentbase.entrypoints.server.routes;

import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.run.RunHealth;
import io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends;
import io.github.paopaonb666.agentbase.extensions.logqueue.LogQueueForwarder;
import io.github.paopaonb666.agentbase.extensions.logqueue.LogQueuePublisher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.ResponseEntity;

import java.lang.reflect.Constructor;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** /health log_queue 组件与 /metrics log_queue_* 指标接入。 */
class LogQueueRoutesTest {

    @BeforeEach
    void resetRunHealthBefore() {
        RunHealth.reset();
    }

    @AfterEach
    void resetRunHealthAfter() {
        RunHealth.reset();
    }

    private static final class FakePublisher implements LogQueuePublisher {
        int connectFailures;
        Integer depth;
        boolean closed;

        @Override
        public void connect() {
            if (connectFailures > 0) {
                connectFailures--;
                throw new RuntimeException("connect_error");
            }
        }

        @Override
        public void publish(List<String> messages) {
        }

        @Override
        public void keepalive() {
        }

        @Override
        public Integer queueDepth() {
            return depth;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static Settings settings() {
        return Settings.load(Map.of(
                "ENV", "development",
                "LLM_API_KEY", "sk-test",
                "LLM_BASE_URL", "http://health-logqueue",
                "HEALTH_PROBE_MODEL", "false",
                "CHECKPOINTER_BACKEND", "memory",
                "REDIS_ENABLED", "false",
                "MEMORY_ENABLED", "false"), null);
    }

    private static AgentRuntime runtimeWithLogQueue(LogQueueForwarder forwarder) throws Exception {
        Settings settings = settings();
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
        AgentRuntime runtime = ctor.newInstance(settings, null, Map.of(), null, checkpointer,
                null, null, null, null, null);
        var field = AgentRuntime.class.getDeclaredField("logQueue");
        field.setAccessible(true);
        field.set(runtime, forwarder);
        return runtime;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> health(AgentRuntime runtime) {
        return (Map<String, Object>) new SystemRoutes(runtime, new AuthBackends.HmacHeaderAuth()).health();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> components(Map<String, Object> health) {
        return (Map<String, String>) health.get("components");
    }

    @Test
    void healthReportsLogQueueErrorAndOk() throws Exception {
        Settings.LogQueueSettings s = new Settings().logQueue;
        FakePublisher failing = new FakePublisher();
        failing.connectFailures = 1;
        LogQueueForwarder errorForwarder = new LogQueueForwarder(s, failing, false, System::nanoTime, null);
        AgentRuntime errorRuntime = runtimeWithLogQueue(errorForwarder);
        try {
            Map<String, Object> health = health(errorRuntime);
            assertEquals("error", components(health).get("log_queue"));
            assertEquals("degraded", health.get("status"));
        } finally {
            errorRuntime.close();
        }

        FakePublisher healthyPublisher = new FakePublisher();
        Settings.LogQueueSettings okSettings = new Settings().logQueue;
        okSettings.flushIntervalSeconds = 0.01;
        LogQueueForwarder okForwarder = new LogQueueForwarder(okSettings, healthyPublisher, true,
                System::nanoTime, null);
        AgentRuntime okRuntime = runtimeWithLogQueue(okForwarder);
        try {
            long deadline = System.nanoTime() + 3_000_000_000L;
            while (!"ok".equals(okForwarder.health()) && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            Map<String, Object> health = health(okRuntime);
            assertEquals("ok", components(health).get("log_queue"));
            assertEquals("ok", health.get("status"));
        } finally {
            okRuntime.close();
        }
    }

    @Test
    void metricsIncludeLogQueueCountersAndReadyDepth() throws Exception {
        Settings.LogQueueSettings s = new Settings().logQueue;
        s.flushIntervalSeconds = 0.01;
        FakePublisher publisher = new FakePublisher();
        publisher.depth = 5;
        LogQueueForwarder forwarder = new LogQueueForwarder(s, publisher, true, System::nanoTime, null);
        AgentRuntime runtime = runtimeWithLogQueue(forwarder);
        try {
            long deadline = System.nanoTime() + 3_000_000_000L;
            while (!"ok".equals(forwarder.health()) && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            ResponseEntity<String> response = new SystemRoutes(runtime,
                    new AuthBackends.HmacHeaderAuth()).metrics();
            String body = response.getBody();
            assertTrue(body.contains("log_queue_published_total 0"), body);
            assertTrue(body.contains("log_queue_dropped_total 0"), body);
            assertTrue(body.contains("log_queue_publish_failures_total 0"), body);
            assertTrue(body.contains("log_queue_pending 0"), body);
            assertTrue(body.contains("log_queue_ready 5"), body);
        } finally {
            runtime.close();
        }
    }
}
