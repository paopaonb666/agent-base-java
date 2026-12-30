package io.github.paopaonb666.agentbase.core.config;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W1 RunSettings 默认值、覆盖与非法值校验。 */
class SettingsRunTest {

    @Test
    void defaultsMatchV3ConfigTable() {
        Settings s = Settings.load(Map.of("ENV", "development"), null);
        assertEquals(3, s.run.maxAttempts);
        assertEquals(60, s.run.leaseSeconds);
        assertEquals(10, s.run.busyMaxRetries);
        assertEquals(3, s.run.busyRetrySeconds);
        assertEquals(3, s.run.maxActivePerUser);
    }

    @Test
    void overridesAreApplied() {
        Settings s = Settings.load(Map.of(
                "ENV", "development",
                "RUN_MAX_ATTEMPTS", "5",
                "RUN_LEASE_SECONDS", "90",
                "RUN_BUSY_MAX_RETRIES", "2",
                "RUN_BUSY_RETRY_SECONDS", "7",
                "RUN_MAX_ACTIVE_PER_USER", "0"), null);
        assertEquals(5, s.run.maxAttempts);
        assertEquals(90, s.run.leaseSeconds);
        assertEquals(2, s.run.busyMaxRetries);
        assertEquals(7, s.run.busyRetrySeconds);
        assertEquals(0, s.run.maxActivePerUser);
    }

    @Test
    void invalidValuesFailFast() {
        assertInvalid("RUN_MAX_ATTEMPTS", "0", "RUN_MAX_ATTEMPTS");
        assertInvalid("RUN_LEASE_SECONDS", "0", "RUN_LEASE_SECONDS");
        assertInvalid("RUN_BUSY_MAX_RETRIES", "-1", "RUN_BUSY_MAX_RETRIES");
        assertInvalid("RUN_BUSY_RETRY_SECONDS", "-1", "RUN_BUSY_RETRY_SECONDS");
        assertInvalid("RUN_MAX_ACTIVE_PER_USER", "-1", "RUN_MAX_ACTIVE_PER_USER");
    }

    @Test
    void w3DefaultsMatchConfigTable() {
        Settings s = Settings.load(Map.of("ENV", "development"), null);
        assertEquals("inline", s.run.executionMode);
        assertEquals(true, s.run.autoTakeover);
        assertEquals("", s.run.queueUrl.value());
        assertEquals("agent-base.runs.execute", s.run.queueName);
        assertEquals(15, s.run.reaperIntervalSeconds);
        assertEquals(2, s.run.workerConcurrency);
        assertEquals(true, s.run.workerMaintenanceEnabled);
        assertEquals(true, s.run.workerRelayEnabled);
        assertEquals(true, s.run.outboxRelayEnabled);
        assertEquals(25, s.run.drainTimeoutSeconds);
        assertEquals(60, s.run.queueStaleSeconds);
        assertEquals(50, s.run.reaperBatch);
        assertEquals(30, s.run.retentionDays);
        assertEquals(30, s.run.eventsRetentionDays);
        assertEquals(86400, s.run.interruptedTtlSeconds);
    }

    @Test
    void w3OverridesAndQueueModeValidation() {
        Settings s = Settings.load(Map.ofEntries(
                Map.entry("ENV", "development"),
                Map.entry("RUN_EXECUTION_MODE", "queue"),
                Map.entry("RUN_QUEUE_URL", "amqp://guest:guest@127.0.0.1:5672/%2F"),
                Map.entry("RUN_AUTO_TAKEOVER", "false"),
                Map.entry("RUN_QUEUE_NAME", "custom.runs"),
                Map.entry("RUN_REAPER_INTERVAL_SECONDS", "5"),
                Map.entry("RUN_WORKER_CONCURRENCY", "4"),
                Map.entry("RUN_WORKER_MAINTENANCE_ENABLED", "false"),
                Map.entry("RUN_WORKER_RELAY_ENABLED", "false"),
                Map.entry("RUN_OUTBOX_RELAY_ENABLED", "false"),
                Map.entry("RUN_DRAIN_TIMEOUT_SECONDS", "10"),
                Map.entry("RUN_QUEUE_STALE_SECONDS", "30"),
                Map.entry("RUN_REAPER_BATCH", "7"),
                Map.entry("RUN_RETENTION_DAYS", "14"),
                Map.entry("RUN_EVENTS_RETENTION_DAYS", "21"),
                Map.entry("RUN_INTERRUPTED_TTL_SECONDS", "600")), null);
        assertEquals("queue", s.run.executionMode);
        assertEquals("amqp://guest:guest@127.0.0.1:5672/%2F", s.run.queueUrl.value());
        assertEquals(false, s.run.autoTakeover);
        assertEquals("custom.runs", s.run.queueName);
        assertEquals(5, s.run.reaperIntervalSeconds);
        assertEquals(4, s.run.workerConcurrency);
        assertEquals(false, s.run.workerMaintenanceEnabled);
        assertEquals(false, s.run.workerRelayEnabled);
        assertEquals(false, s.run.outboxRelayEnabled);
        assertEquals(10, s.run.drainTimeoutSeconds);
        assertEquals(30, s.run.queueStaleSeconds);
        assertEquals(7, s.run.reaperBatch);
        assertEquals(14, s.run.retentionDays);
        assertEquals(21, s.run.eventsRetentionDays);
        assertEquals(600, s.run.interruptedTtlSeconds);

        Settings.SettingsError missingUrl = assertThrows(Settings.SettingsError.class,
                () -> Settings.load(Map.of("ENV", "development",
                        "RUN_EXECUTION_MODE", "queue"), null));
        assertTrue(missingUrl.getMessage().contains("RUN_QUEUE_URL"), missingUrl.getMessage());
        assertInvalid("RUN_EXECUTION_MODE", "sync", "RUN_EXECUTION_MODE");
        assertInvalid("RUN_QUEUE_URL", "http://x", "RUN_QUEUE_URL");
        assertInvalid("RUN_REAPER_INTERVAL_SECONDS", "0", "RUN_REAPER_INTERVAL_SECONDS");
        assertInvalid("RUN_WORKER_CONCURRENCY", "0", "RUN_WORKER_CONCURRENCY");
        assertInvalid("RUN_DRAIN_TIMEOUT_SECONDS", "0", "RUN_DRAIN_TIMEOUT_SECONDS");
        assertInvalid("RUN_QUEUE_STALE_SECONDS", "0", "RUN_QUEUE_STALE_SECONDS");
        assertInvalid("RUN_REAPER_BATCH", "0", "RUN_REAPER_BATCH");
        assertInvalid("RUN_RETENTION_DAYS", "0", "RUN_RETENTION_DAYS");
        assertInvalid("RUN_EVENTS_RETENTION_DAYS", "0", "RUN_EVENTS_RETENTION_DAYS");
        assertInvalid("RUN_INTERRUPTED_TTL_SECONDS", "0", "RUN_INTERRUPTED_TTL_SECONDS");
        assertInvalid("RUN_QUEUE_NAME", "bad name", "RUN_QUEUE_NAME");
    }

    @Test
    void w4LiveStreamAndSseDefaultsOverridesAndValidation() {
        Settings defaults = Settings.load(Map.of("ENV", "development"), null);
        assertEquals("redis-stream", defaults.run.liveStream);
        assertEquals(2000, defaults.run.sseIdleProbeMs);
        assertEquals(3, defaults.run.sseMaxPerUser);
        assertEquals(200, defaults.run.sseReplayBatch);
        assertEquals(2000, defaults.run.eventsPruneKeep);

        Settings custom = Settings.load(Map.of(
                "ENV", "development",
                "RUN_LIVE_STREAM", "off",
                "RUN_SSE_IDLE_PROBE_MS", "50",
                "RUN_SSE_MAX_PER_USER", "1",
                "RUN_SSE_REPLAY_BATCH", "10",
                "RUN_EVENTS_PRUNE_KEEP", "5"), null);
        assertEquals("off", custom.run.liveStream);
        assertEquals(50, custom.run.sseIdleProbeMs);
        assertEquals(1, custom.run.sseMaxPerUser);
        assertEquals(10, custom.run.sseReplayBatch);
        assertEquals(5, custom.run.eventsPruneKeep);

        assertInvalid("RUN_LIVE_STREAM", "kafka", "RUN_LIVE_STREAM");
        assertInvalid("RUN_SSE_IDLE_PROBE_MS", "49", "RUN_SSE_IDLE_PROBE_MS");
        assertInvalid("RUN_SSE_MAX_PER_USER", "0", "RUN_SSE_MAX_PER_USER");
        assertInvalid("RUN_SSE_REPLAY_BATCH", "0", "RUN_SSE_REPLAY_BATCH");
        assertInvalid("RUN_EVENTS_PRUNE_KEEP", "0", "RUN_EVENTS_PRUNE_KEEP");
    }

    @Test
    void dottedSectionKeysAreLifted() {
        Settings s = Settings.load(Map.of("ENV", "development", "run.max_attempts", "4"), null);
        assertEquals(4, s.run.maxAttempts);
    }

    private static void assertInvalid(String key, String value, String expectedFragment) {
        Settings.SettingsError error = assertThrows(Settings.SettingsError.class,
                () -> Settings.load(Map.of("ENV", "development", key, value), null));
        assertTrue(error.getMessage().contains(expectedFragment), error.getMessage());
    }
}
