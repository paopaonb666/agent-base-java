package io.github.paopaonb666.agentbase.entrypoints.server;

import ch.qos.logback.classic.Logger;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.extensions.Observability;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ServerConfiguration 装配日志外送：默认关闭零行为；启用但 broker 不可达不阻塞启动。 */
class ServerConfigurationLogQueueTest {

    private static Settings base(String... pairs) {
        Map<String, String> env = new java.util.LinkedHashMap<>();
        env.put("ENV", "development");
        env.put("LLM_PROVIDER", "openai-compatible");
        env.put("LLM_BASE_URL", "http://127.0.0.1:1/v1");
        env.put("LLM_API_KEY", "test");
        env.put("CHECKPOINTER_BACKEND", "memory");
        env.put("REDIS_ENABLED", "false");
        env.put("MEMORY_ENABLED", "false");
        for (int i = 0; i < pairs.length; i += 2) {
            env.put(pairs[i], pairs[i + 1]);
        }
        return Settings.load(env, null);
    }

    private static boolean hasQueueAppender() {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        java.util.Iterator<ch.qos.logback.core.Appender<ch.qos.logback.classic.spi.ILoggingEvent>> it =
                root.iteratorForAppenders();
        while (it.hasNext()) {
            if (Observability.LOG_QUEUE_HANDLER_NAME.equals(it.next().getName())) {
                return true;
            }
        }
        return false;
    }

    @Test
    void disabledLeavesLogQueueNull() {
        AgentRuntime runtime = new ServerConfiguration().agentRuntime(base());
        try {
            assertNull(runtime.logQueue());
        } finally {
            runtime.close();
            Observability.setupLogging(false, null);
        }
    }

    @Test
    void enabledUnreachableBrokerDoesNotBlockStartup() {
        long started = System.nanoTime();
        AgentRuntime runtime = new ServerConfiguration().agentRuntime(base(
                "LOG_QUEUE_ENABLED", "true",
                "LOG_QUEUE_URL", "amqp://agentbase:agentbase@127.0.0.1:1/%2F",
                "LOG_QUEUE_FLUSH_INTERVAL_SECONDS", "0.01",
                "LOG_QUEUE_RECONNECT_MAX_SECONDS", "0.05",
                "LOG_QUEUE_DRAIN_TIMEOUT_SECONDS", "0.1"));
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;
        try {
            assertNotNull(runtime.logQueue());
            assertTrue(elapsedMs < 3000, "startup blocked for " + elapsedMs + "ms");
            assertTrue(hasQueueAppender());
        } finally {
            runtime.close();
            Observability.setupLogging(false, null);
        }
    }
}
