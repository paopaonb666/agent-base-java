package io.github.paopaonb666.agentbase.core.config;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Wave 3 配置节：限流/幂等/任务队列/MySQL 池/可观测性/LLM 并发。 */
class SettingsWave3Test {

    private static Map<String, String> env(String... pairs) {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("ENV", "development");
        for (int i = 0; i < pairs.length; i += 2) {
            out.put(pairs[i], pairs[i + 1]);
        }
        return out;
    }

    private static Settings.SettingsError errorOf(Map<String, String> overrides) {
        return assertThrows(Settings.SettingsError.class, () -> Settings.load(overrides, null));
    }

    @Test
    void defaultsAreOffAndBackwardCompatible() {
        Settings s = Settings.load(env(), null);
        assertFalse(s.rateLimit.enabled);
        assertEquals(60, s.rateLimit.requestsPerMinute);
        assertEquals(10, s.rateLimit.burst);
        assertTrue(s.rateLimit.failOpen);
        assertEquals(List.of("/v1/agents/", "/v1/runs", "/v1/usage"), s.rateLimit.protectedPrefixes);
        assertFalse(s.idempotency.enabled);
        assertEquals(300, s.idempotency.ttlSeconds);
        assertFalse(s.taskQueue.enabled);
        assertEquals("rabbitmq", s.taskQueue.backend);
        assertTrue(s.taskQueue.embeddedWorker);
        assertEquals(List.of("memory_capture", "ingest", "scheduler", "retention"), s.taskQueue.taskTypes);
        assertEquals(List.of(30, 120, 600), s.taskQueue.retryDelaysSeconds);
        assertEquals(3, s.taskQueue.maxAttempts);
        assertEquals(1, s.taskQueue.prefetchCount);
        assertEquals(300.0, s.taskQueue.taskTimeoutSeconds);
        assertEquals(30.0, s.taskQueue.reconnectMaxSeconds);
        assertEquals(0, s.mysqlPool.size);
        assertEquals(0, s.mysqlPool.minSize);
        assertEquals(10.0, s.mysqlPool.acquireTimeoutSeconds);
        assertEquals(10.0, s.mysqlPool.connectTimeoutSeconds);
        assertEquals("", s.observability.metricsToken.value());
        assertEquals(1.0, s.observability.slowRequestThresholdSeconds);
        assertEquals(2, s.llm.maxConcurrency);
        assertEquals(0, s.rateLimitPerMinute);
    }

    @Test
    void parsesRateLimitAndIdempotencySections() {
        Settings s = Settings.load(env(
                "RATE_LIMIT_ENABLED", "true",
                "RATE_LIMIT_REQUESTS_PER_MINUTE", "120",
                "RATE_LIMIT_BURST", "20",
                "RATE_LIMIT_FAIL_OPEN", "false",
                "RATE_LIMIT_PROTECTED_PREFIXES", "/v1/agents/,/v1/knowledge/",
                "IDEMPOTENCY_ENABLED", "true",
                "IDEMPOTENCY_TTL_SECONDS", "90",
                "IDEMPOTENCY_PROTECTED_PREFIXES", "/v1/agents/"), null);
        assertTrue(s.rateLimit.enabled);
        assertEquals(120, s.rateLimit.requestsPerMinute);
        assertEquals(20, s.rateLimit.burst);
        assertFalse(s.rateLimit.failOpen);
        assertEquals(List.of("/v1/agents/", "/v1/knowledge/"), s.rateLimit.protectedPrefixes);
        assertTrue(s.idempotency.enabled);
        assertEquals(90, s.idempotency.ttlSeconds);
        assertEquals(List.of("/v1/agents/"), s.idempotency.protectedPrefixes);
    }

    @Test
    void legacyRateLimitPerMinuteStaysRootField() {
        Settings s = Settings.load(env("RATE_LIMIT_PER_MINUTE", "30"), null);
        assertEquals(30, s.rateLimitPerMinute);
        assertFalse(s.rateLimit.enabled, "旧键不得意外开启 WP1 中间件");
        assertEquals(60, s.rateLimit.requestsPerMinute);
    }

    @Test
    void parsesTaskQueueSection() {
        Settings s = Settings.load(env(
                "TASK_QUEUE_ENABLED", "true",
                "TASK_QUEUE_BACKEND", "rabbitmq",
                "TASK_QUEUE_URL", "amqp://u:p@broker:5673/%2F",
                "TASK_QUEUE_PASSWORD", "override",
                "TASK_QUEUE_VHOST", "/tasks",
                "TASK_QUEUE_EXCHANGE", "app.tasks",
                "TASK_QUEUE_EVENTS_EXCHANGE", "app.events",
                "TASK_QUEUE_DEAD_LETTER_EXCHANGE", "app.dlx",
                "TASK_QUEUE_CAPTURE_QUEUE", "q.capture",
                "TASK_QUEUE_INGEST_QUEUE", "q.ingest",
                "TASK_QUEUE_SCHEDULER_QUEUE", "q.scheduler",
                "TASK_QUEUE_RETENTION_QUEUE", "q.retention",
                "TASK_QUEUE_TASK_TYPES", "memory_capture,ingest",
                "TASK_QUEUE_RETRY_DELAYS_SECONDS", "5,60",
                "TASK_QUEUE_MAX_ATTEMPTS", "5",
                "TASK_QUEUE_PREFETCH_COUNT", "4",
                "TASK_QUEUE_TASK_TIMEOUT_SECONDS", "12.5",
                "TASK_QUEUE_RECONNECT_MAX_SECONDS", "45",
                "TASK_QUEUE_EMBEDDED_WORKER", "false"), null);
        assertTrue(s.taskQueue.enabled);
        assertEquals("amqp://u:p@broker:5673/%2F", s.taskQueue.url.value());
        assertEquals("override", s.taskQueue.password.value());
        assertEquals("override", s.taskQueue.effectivePassword());
        assertEquals("/tasks", s.taskQueue.vhost);
        assertEquals("app.tasks", s.taskQueue.exchange);
        assertEquals("app.events", s.taskQueue.eventsExchange);
        assertEquals("app.dlx", s.taskQueue.deadLetterExchange);
        assertEquals("q.capture", s.taskQueue.captureQueue);
        assertEquals("q.ingest", s.taskQueue.ingestQueue);
        assertEquals("q.scheduler", s.taskQueue.schedulerQueue);
        assertEquals("q.retention", s.taskQueue.retentionQueue);
        assertEquals(List.of("memory_capture", "ingest"), s.taskQueue.taskTypes);
        assertEquals(List.of(5, 60), s.taskQueue.retryDelaysSeconds);
        assertEquals(5, s.taskQueue.maxAttempts);
        assertEquals(4, s.taskQueue.prefetchCount);
        assertEquals(12.5, s.taskQueue.taskTimeoutSeconds);
        assertEquals(45.0, s.taskQueue.reconnectMaxSeconds);
        assertFalse(s.taskQueue.embeddedWorker);
    }

    @Test
    void taskQueueEffectivePasswordFallsBackToUrl() {
        Settings s = Settings.load(env(
                "TASK_QUEUE_URL", "amqp://user:s3cr%40t@broker:5672/%2F"), null);
        assertEquals("s3cr@t", s.taskQueue.effectivePassword());
    }

    @Test
    void parsesMysqlPoolObservabilityAndLlmConcurrency() {
        Settings s = Settings.load(env(
                "MYSQL_POOL_SIZE", "20",
                "MYSQL_POOL_MIN", "4",
                "MYSQL_POOL_CORE_SIZE", "6",
                "MYSQL_POOL_TOOLLOG_SIZE", "7",
                "MYSQL_POOL_MEMORY_SIZE", "8",
                "MYSQL_POOL_FILESTORE_SIZE", "9",
                "MYSQL_POOL_ACQUIRE_TIMEOUT_SECONDS", "3.5",
                "MYSQL_POOL_CONNECT_TIMEOUT_SECONDS", "4.5",
                "METRICS_TOKEN", "secret-token",
                "SLOW_REQUEST_THRESHOLD_SECONDS", "2.5",
                "LLM_MAX_CONCURRENCY", "7"), null);
        assertEquals(20, s.mysqlPool.size);
        assertEquals(4, s.mysqlPool.minSize);
        assertEquals(6, s.mysqlPool.coreSize);
        assertEquals(7, s.mysqlPool.toollogSize);
        assertEquals(8, s.mysqlPool.memorySize);
        assertEquals(9, s.mysqlPool.filestoreSize);
        assertEquals(3.5, s.mysqlPool.acquireTimeoutSeconds);
        assertEquals(4.5, s.mysqlPool.connectTimeoutSeconds);
        assertEquals("secret-token", s.observability.metricsToken.value());
        assertEquals(2.5, s.observability.slowRequestThresholdSeconds);
        assertEquals(7, s.llm.maxConcurrency);
    }

    @Test
    void rejectsInvalidRateLimitAndIdempotencyValues() {
        assertTrue(errorOf(env("RATE_LIMIT_REQUESTS_PER_MINUTE", "0")).getMessage()
                .contains("RATE_LIMIT_REQUESTS_PER_MINUTE"));
        assertTrue(errorOf(env("RATE_LIMIT_BURST", "0")).getMessage()
                .contains("RATE_LIMIT_BURST"));
        assertTrue(errorOf(env("RATE_LIMIT_PROTECTED_PREFIXES", "v1/agents"))
                .getMessage().contains("RATE_LIMIT_PROTECTED_PREFIXES"));
        assertTrue(errorOf(env("IDEMPOTENCY_TTL_SECONDS", "0")).getMessage()
                .contains("IDEMPOTENCY_TTL_SECONDS"));
        assertTrue(errorOf(env("IDEMPOTENCY_PROTECTED_PREFIXES", "bad"))
                .getMessage().contains("IDEMPOTENCY_PROTECTED_PREFIXES"));
    }

    @Test
    void rejectsInvalidTaskQueueValues() {
        assertTrue(errorOf(env("TASK_QUEUE_BACKEND", "kafka")).getMessage()
                .contains("TASK_QUEUE_BACKEND"));
        assertTrue(errorOf(env("TASK_QUEUE_URL", "http://broker")).getMessage()
                .contains("TASK_QUEUE_URL"));
        assertTrue(errorOf(env("TASK_QUEUE_VHOST", "bad vhost")).getMessage()
                .contains("TASK_QUEUE_VHOST"));
        assertTrue(errorOf(env("TASK_QUEUE_EXCHANGE", "amq.gen-x")).getMessage()
                .contains("TASK_QUEUE_EXCHANGE"));
        assertTrue(errorOf(env("TASK_QUEUE_TASK_TYPES", "memory_capture,unknown")).getMessage()
                .contains("unknown TASK_QUEUE_TASK_TYPES"));
        assertTrue(errorOf(env("TASK_QUEUE_TASK_TYPES", "ingest,ingest")).getMessage()
                .contains("duplicates"));
        assertTrue(errorOf(env("TASK_QUEUE_RETRY_DELAYS_SECONDS", "")).getMessage()
                .contains("must not be empty"));
        assertTrue(errorOf(env("TASK_QUEUE_RETRY_DELAYS_SECONDS", "0")).getMessage()
                .contains(">= 1"));
        assertTrue(errorOf(env("TASK_QUEUE_MAX_ATTEMPTS", "0")).getMessage()
                .contains("TASK_QUEUE_MAX_ATTEMPTS"));
        assertTrue(errorOf(env("TASK_QUEUE_PREFETCH_COUNT", "0")).getMessage()
                .contains("TASK_QUEUE_PREFETCH_COUNT"));
        assertTrue(errorOf(env("TASK_QUEUE_TASK_TIMEOUT_SECONDS", "0")).getMessage()
                .contains("TASK_QUEUE_TASK_TIMEOUT_SECONDS"));
        assertTrue(errorOf(env("TASK_QUEUE_RECONNECT_MAX_SECONDS", "-1")).getMessage()
                .contains("TASK_QUEUE_RECONNECT_MAX_SECONDS"));
    }

    @Test
    void rejectsInvalidMysqlPoolObservabilityAndConcurrency() {
        assertTrue(errorOf(env("MYSQL_POOL_SIZE", "-1")).getMessage()
                .contains("MYSQL_POOL_SIZE"));
        assertTrue(errorOf(env("MYSQL_POOL_SIZE", "2", "MYSQL_POOL_MIN", "3")).getMessage()
                .contains("MYSQL_POOL_MIN"));
        assertTrue(errorOf(env("MYSQL_POOL_ACQUIRE_TIMEOUT_SECONDS", "0")).getMessage()
                .contains("MYSQL_POOL_ACQUIRE_TIMEOUT_SECONDS"));
        assertTrue(errorOf(env("MYSQL_POOL_CONNECT_TIMEOUT_SECONDS", "0")).getMessage()
                .contains("MYSQL_POOL_CONNECT_TIMEOUT_SECONDS"));
        assertTrue(errorOf(env("SLOW_REQUEST_THRESHOLD_SECONDS", "0")).getMessage()
                .contains("SLOW_REQUEST_THRESHOLD_SECONDS"));
        assertTrue(errorOf(env("LLM_MAX_CONCURRENCY", "0")).getMessage()
                .contains("LLM_MAX_CONCURRENCY"));
    }

    @Test
    void productionRejectsPlaceholderMysqlPassword() {
        Map<String, String> base = new LinkedHashMap<>();
        base.put("ENV", "production");
        base.put("LLM_API_KEY", "sk-test");
        base.put("MEMORY_AUTH_SECRET", "sec");
        base.put("RATE_LIMIT_PER_MINUTE", "60");
        base.put("CHECKPOINTER_BACKEND", "mysql");
        base.put("CHECKPOINTER_MYSQL_USER", "app");
        base.put("CHECKPOINTER_MYSQL_DATABASE", "agent_base");
        base.put("CHECKPOINTER_MYSQL_PASSWORD", "agent");
        Settings placeholder = Settings.load(base, null);
        Settings.SettingsError error = assertThrows(Settings.SettingsError.class,
                placeholder::ensureProductionReady);
        assertTrue(error.getMessage().contains("placeholder"), error.getMessage());

        base.put("CHECKPOINTER_MYSQL_PASSWORD", "real-password");
        Settings.load(base, null).ensureProductionReady();
    }
}
