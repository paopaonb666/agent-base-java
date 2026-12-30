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
