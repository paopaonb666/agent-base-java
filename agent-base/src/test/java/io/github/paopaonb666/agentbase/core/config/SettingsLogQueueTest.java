package io.github.paopaonb666.agentbase.core.config;

import io.github.paopaonb666.agentbase.extensions.logqueue.AmqpSupport;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 日志外送队列配置节（ADR-015）：默认值、env 解析、校验器与 production 占位密码拒绝。 */
class SettingsLogQueueTest {

    private static Settings load(String... pairs) {
        Map<String, String> env = new java.util.LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            env.put(pairs[i], pairs[i + 1]);
        }
        return Settings.load(env, null);
    }

    @Test
    void defaultsMatchPythonContract() {
        Settings s = load();
        assertFalse(s.logQueue.enabled);
        assertEquals("rabbitmq", s.logQueue.backend);
        assertEquals("amqp://agentbase:agentbase@127.0.0.1:5672/%2F", s.logQueue.url.value());
        assertEquals("", s.logQueue.password.value());
        assertEquals("agent-base.logs", s.logQueue.exchange);
        assertEquals("agent-base.logs.app", s.logQueue.queue);
        assertEquals("", s.logQueue.vhost);
        assertEquals(10_000, s.logQueue.queueSize);
        assertEquals(200, s.logQueue.batchSize);
        assertEquals(0.5, s.logQueue.flushIntervalSeconds);
        assertEquals(30.0, s.logQueue.reconnectMaxSeconds);
        assertEquals(5.0, s.logQueue.drainTimeoutSeconds);
        assertEquals(0, s.logQueue.retentionDays);
    }

    @Test
    void envVarsLiftIntoSection() {
        Settings s = load(
                "LOG_QUEUE_ENABLED", "true",
                "LOG_QUEUE_BACKEND", "rabbitmq",
                "LOG_QUEUE_URL", "amqps://u:p@broker.example:5671/%2F",
                "LOG_QUEUE_PASSWORD", "override",
                "LOG_QUEUE_EXCHANGE", "my.exchange",
                "LOG_QUEUE_QUEUE", "my.queue",
                "LOG_QUEUE_VHOST", "prod/team",
                "LOG_QUEUE_QUEUE_SIZE", "7",
                "LOG_QUEUE_BATCH_SIZE", "9",
                "LOG_QUEUE_FLUSH_INTERVAL_SECONDS", "1.5",
                "LOG_QUEUE_RECONNECT_MAX_SECONDS", "12",
                "LOG_QUEUE_DRAIN_TIMEOUT_SECONDS", "2.5",
                "LOG_QUEUE_RETENTION_DAYS", "30");
        assertTrue(s.logQueue.enabled);
        assertEquals("amqps://u:p@broker.example:5671/%2F", s.logQueue.url.value());
        assertEquals("override", s.logQueue.password.value());
        assertEquals("my.exchange", s.logQueue.exchange);
        assertEquals("my.queue", s.logQueue.queue);
        assertEquals("prod/team", s.logQueue.vhost);
        assertEquals(7, s.logQueue.queueSize);
        assertEquals(9, s.logQueue.batchSize);
        assertEquals(1.5, s.logQueue.flushIntervalSeconds);
        assertEquals(12.0, s.logQueue.reconnectMaxSeconds);
        assertEquals(2.5, s.logQueue.drainTimeoutSeconds);
        assertEquals(30, s.logQueue.retentionDays);
        assertEquals("override", s.logQueue.effectivePassword());
    }

    @Test
    void invalidValuesAreRejectedWithEnvName() {
        assertTrue(assertThrows(Settings.SettingsError.class, () -> load("LOG_QUEUE_BACKEND", "kafka"))
                .getMessage().contains("unknown LOG_QUEUE_BACKEND 'kafka'"));
        assertTrue(assertThrows(Settings.SettingsError.class, () -> load("LOG_QUEUE_URL", "redis://127.0.0.1:6379/0"))
                .getMessage().contains("LOG_QUEUE_URL must start with one of"));
        assertTrue(assertThrows(Settings.SettingsError.class, () -> load("LOG_QUEUE_EXCHANGE", "amq.topic"))
                .getMessage().contains("LOG_QUEUE_EXCHANGE must not start with 'amq.'"));
        assertTrue(assertThrows(Settings.SettingsError.class, () -> load("LOG_QUEUE_QUEUE", "bad name"))
                .getMessage().contains("LOG_QUEUE_QUEUE must match"));
        assertTrue(assertThrows(Settings.SettingsError.class, () -> load("LOG_QUEUE_QUEUE", "x".repeat(65)))
                .getMessage().contains("LOG_QUEUE_QUEUE must match"));
        assertTrue(assertThrows(Settings.SettingsError.class, () -> load("LOG_QUEUE_VHOST", "bad vhost"))
                .getMessage().contains("LOG_QUEUE_VHOST must match"));
        assertTrue(assertThrows(Settings.SettingsError.class, () -> load("LOG_QUEUE_QUEUE_SIZE", "0"))
                .getMessage().contains("LOG_QUEUE_QUEUE_SIZE must be >= 1"));
        assertTrue(assertThrows(Settings.SettingsError.class, () -> load("LOG_QUEUE_BATCH_SIZE", "0"))
                .getMessage().contains("LOG_QUEUE_BATCH_SIZE must be >= 1"));
        assertTrue(assertThrows(Settings.SettingsError.class, () -> load("LOG_QUEUE_FLUSH_INTERVAL_SECONDS", "Infinity"))
                .getMessage().contains("LOG_QUEUE_FLUSH_INTERVAL_SECONDS must be finite and > 0"));
        assertTrue(assertThrows(Settings.SettingsError.class, () -> load("LOG_QUEUE_RECONNECT_MAX_SECONDS", "NaN"))
                .getMessage().contains("LOG_QUEUE_RECONNECT_MAX_SECONDS must be finite and > 0"));
        assertTrue(assertThrows(Settings.SettingsError.class, () -> load("LOG_QUEUE_DRAIN_TIMEOUT_SECONDS", "0"))
                .getMessage().contains("LOG_QUEUE_DRAIN_TIMEOUT_SECONDS must be finite and > 0"));
        assertTrue(assertThrows(Settings.SettingsError.class, () -> load("LOG_QUEUE_RETENTION_DAYS", "-1"))
                .getMessage().contains("LOG_QUEUE_RETENTION_DAYS must be >= 0"));
    }

    @Test
    void urlErrorReportsSchemeOnly() {
        Settings.SettingsError error = assertThrows(Settings.SettingsError.class,
                () -> load("LOG_QUEUE_URL", "amqp+ssl://user:top-secret@127.0.0.1:5672/%2F"));
        assertTrue(error.getMessage().contains("got scheme 'amqp+ssl'"), error.getMessage());
        assertFalse(error.getMessage().contains("top-secret"), error.getMessage());
    }

    @Test
    void productionRejectsPlaceholderPasswordWhenEnabled() {
        Settings s = load(
                "ENV", "production",
                "LLM_API_KEY", "sk-test",
                "MEMORY_ENABLED", "false",
                "RATE_LIMIT_PER_MINUTE", "1",
                "CHECKPOINTER_BACKEND", "memory",
                "LOG_QUEUE_ENABLED", "true");
        Settings.SettingsError error = assertThrows(Settings.SettingsError.class, s::ensureProductionReady);
        assertTrue(error.getMessage().contains("LOG_QUEUE_PASSWORD must not be the placeholder"), error.getMessage());
        assertFalse(error.getMessage().contains("agentbase"), error.getMessage());
    }

    @Test
    void productionRejectsPlaceholderOverride() {
        Settings s = load(
                "ENV", "production",
                "LLM_API_KEY", "sk-test",
                "MEMORY_ENABLED", "false",
                "RATE_LIMIT_PER_MINUTE", "1",
                "CHECKPOINTER_BACKEND", "memory",
                "LOG_QUEUE_ENABLED", "true",
                "LOG_QUEUE_URL", "amqp://agentbase:real-one@127.0.0.1:5672/%2F",
                "LOG_QUEUE_PASSWORD", "agentbase");
        assertThrows(Settings.SettingsError.class, s::ensureProductionReady);
    }

    @Test
    void productionAcceptsRealPasswordAndDisabledPlaceholder() {
        Settings real = load(
                "ENV", "production",
                "LLM_API_KEY", "sk-test",
                "MEMORY_ENABLED", "false",
                "RATE_LIMIT_PER_MINUTE", "1",
                "CHECKPOINTER_BACKEND", "memory",
                "LOG_QUEUE_ENABLED", "true",
                "LOG_QUEUE_PASSWORD", "s3cret-not-placeholder");
        real.ensureProductionReady();

        Settings urlReal = load(
                "ENV", "production",
                "LLM_API_KEY", "sk-test",
                "MEMORY_ENABLED", "false",
                "RATE_LIMIT_PER_MINUTE", "1",
                "CHECKPOINTER_BACKEND", "memory",
                "LOG_QUEUE_ENABLED", "true",
                "LOG_QUEUE_URL", "amqp://agentbase:real-one@127.0.0.1:5672/%2F");
        urlReal.ensureProductionReady();

        Settings disabled = load(
                "ENV", "production",
                "LLM_API_KEY", "sk-test",
                "MEMORY_ENABLED", "false",
                "RATE_LIMIT_PER_MINUTE", "1",
                "CHECKPOINTER_BACKEND", "memory");
        disabled.ensureProductionReady();
    }

    @Test
    void buildConnectionUrlAppliesVhostAndPasswordOverride() {
        Settings.LogQueueSettings s = new Settings().logQueue;
        s.url = Secret.of("amqp://u:p@127.0.0.1:5672/%2F");
        assertEquals("amqp://u:p@127.0.0.1:5672/%2F", AmqpSupport.buildConnectionUrl(s));
        s.vhost = "prod";
        assertEquals("amqp://u:p@127.0.0.1:5672/prod", AmqpSupport.buildConnectionUrl(s));
        s.password = Secret.of("p@ss word");
        assertEquals("amqp://u:p%40ss%20word@127.0.0.1:5672/prod", AmqpSupport.buildConnectionUrl(s));

        Settings.LogQueueSettings bare = new Settings().logQueue;
        bare.url = Secret.of("amqp://127.0.0.1:5672/%2F");
        assertEquals("amqp://127.0.0.1:5672/%2F", AmqpSupport.buildConnectionUrl(bare));
    }

    @Test
    void urlPasswordToleratesMalformedAndDecodesPercent() {
        Settings.LogQueueSettings malformed = new Settings().logQueue;
        malformed.url = Secret.of("amqp://u:p@[::1/vhost");
        assertEquals("", malformed.effectivePassword());

        Settings.LogQueueSettings encoded = new Settings().logQueue;
        encoded.url = Secret.of("amqp://u:p%40x@127.0.0.1:5672/%2F");
        assertEquals("p@x", encoded.effectivePassword());

        Settings.LogQueueSettings bare = new Settings().logQueue;
        bare.url = Secret.of("amqp://127.0.0.1:5672/%2F");
        assertEquals("", bare.effectivePassword());
    }

    @Test
    void endpointDefaultsAndMalformed() {
        Settings.LogQueueSettings s = new Settings().logQueue;
        assertEquals("127.0.0.1:5672", AmqpSupport.endpoint(s));
        s.url = Secret.of("amqps://h.example/%2F");
        assertEquals("h.example:5671", AmqpSupport.endpoint(s));
        s.url = Secret.of("amqp://h:notaport/");
        assertEquals("unknown", AmqpSupport.endpoint(s));
    }
}
