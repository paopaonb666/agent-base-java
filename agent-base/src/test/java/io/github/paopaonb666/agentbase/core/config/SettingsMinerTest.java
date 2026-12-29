package io.github.paopaonb666.agentbase.core.config;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * miner / task_routing / scheduler / retention 配置节（W1.2 + W1.5 配置面）
 * ——默认值与校验文案对齐 Python core/config.py。
 */
class SettingsMinerTest {

    private static Settings load(Map<String, String> env) {
        return Settings.load(env, null);
    }

    @Test
    void minerDefaultsMatchPython() {
        Settings s = load(Map.of("ENV", "development"));
        assertEquals(40, s.miner.maxCandidates);
        assertEquals(6, s.miner.seedQueryCount);
        assertEquals(4, s.miner.extractConcurrency);
        assertEquals(20000, s.miner.fetchMaxChars);
        assertEquals("web_fetch", s.miner.fetchToolName);
        assertEquals("./artifacts/miner", s.miner.artifactDir);
        assertTrue(s.miner.thinExtractRetry);
    }

    @Test
    void minerEnvOverridesAndValidation() {
        Settings s = load(Map.of(
                "ENV", "development",
                "MINER_MAX_CANDIDATES", "12",
                "MINER_SEED_QUERY_COUNT", "3",
                "MINER_EXTRACT_CONCURRENCY", "2",
                "MINER_FETCH_MAX_CHARS", "5000",
                "MINER_FETCH_TOOL_NAME", "web_fetch2",
                "MINER_ARTIFACT_DIR", "/tmp/miner",
                "MINER_THIN_EXTRACT_RETRY", "false"));
        assertEquals(12, s.miner.maxCandidates);
        assertEquals(3, s.miner.seedQueryCount);
        assertEquals(2, s.miner.extractConcurrency);
        assertEquals(5000, s.miner.fetchMaxChars);
        assertEquals("web_fetch2", s.miner.fetchToolName);
        assertEquals("/tmp/miner", s.miner.artifactDir);
        assertFalse(s.miner.thinExtractRetry);

        assertThrows(Settings.SettingsError.class,
                () -> load(Map.of("MINER_MAX_CANDIDATES", "0")));
        assertThrows(Settings.SettingsError.class,
                () -> load(Map.of("MINER_SEED_QUERY_COUNT", "0")));
        assertThrows(Settings.SettingsError.class,
                () -> load(Map.of("MINER_EXTRACT_CONCURRENCY", "0")));
        Settings.SettingsError fetchError = assertThrows(Settings.SettingsError.class,
                () -> load(Map.of("MINER_FETCH_MAX_CHARS", "999")));
        assertTrue(fetchError.getMessage().contains("MINER_FETCH_MAX_CHARS"), fetchError.getMessage());
    }

    @Test
    void taskRoutingDefaultsAndOverrides() {
        Settings s = load(Map.of("ENV", "development"));
        assertTrue(s.taskRouting.enabled);
        assertTrue(s.taskRouting.patterns.contains("挖掘"));
        Settings off = load(Map.of("TASK_ROUTING_ENABLED", "false"));
        assertFalse(off.taskRouting.enabled);
    }

    @Test
    void schedulerDefaultsAndOverrides() {
        Settings s = load(Map.of("ENV", "development"));
        assertFalse(s.scheduler.enabled);
        assertEquals("", s.scheduler.jobsJson);
        Settings on = load(Map.of(
                "SCHEDULER_ENABLED", "true",
                "SCHEDULER_JOBS_JSON", "[{\"name\":\"n\",\"type\":\"noop\",\"schedule\":{\"every_seconds\":60}}]"));
        assertTrue(on.scheduler.enabled);
        assertTrue(on.scheduler.jobsJson.contains("noop"));
    }

    @Test
    void retentionDefaultsAndValidation() {
        Settings s = load(Map.of("ENV", "development"));
        assertFalse(s.retention.enabled);
        assertTrue(s.retention.dryRun);
        assertEquals(90, s.retention.maxIdleDays);
        assertEquals(50, s.retention.batchSize);
        assertFalse(s.retention.auditEnabled);
        assertEquals(90, s.retention.auditDays);

        Settings custom = load(Map.of(
                "RETENTION_ENABLED", "true",
                "RETENTION_DRY_RUN", "false",
                "RETENTION_MAX_IDLE_DAYS", "30",
                "RETENTION_BATCH_SIZE", "10",
                "RETENTION_AUDIT_ENABLED", "true",
                "RETENTION_AUDIT_DAYS", "7"));
        assertTrue(custom.retention.enabled);
        assertFalse(custom.retention.dryRun);
        assertEquals(30, custom.retention.maxIdleDays);
        assertEquals(10, custom.retention.batchSize);
        assertTrue(custom.retention.auditEnabled);
        assertEquals(7, custom.retention.auditDays);

        assertThrows(Settings.SettingsError.class,
                () -> load(Map.of("RETENTION_MAX_IDLE_DAYS", "0")));
        assertThrows(Settings.SettingsError.class,
                () -> load(Map.of("RETENTION_BATCH_SIZE", "0")));
        assertThrows(Settings.SettingsError.class,
                () -> load(Map.of("RETENTION_AUDIT_DAYS", "0")));
    }
}
