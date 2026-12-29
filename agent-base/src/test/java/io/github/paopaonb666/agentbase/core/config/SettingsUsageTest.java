package io.github.paopaonb666.agentbase.core.config;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W5 USAGE_* 配置节：默认值、覆盖与非法值 fail-fast。 */
class SettingsUsageTest {

    @Test
    void defaultsAndOverrides() {
        Settings defaults = Settings.load(Map.of("ENV", "development"), null);
        assertTrue(defaults.usage.enabled);
        assertEquals(1000, defaults.usage.flushIntervalMs);
        assertEquals(200, defaults.usage.batchSize);
        assertEquals(4096, defaults.usage.queueCapacity);
        assertEquals(60, defaults.usage.windowSeconds);

        Settings custom = Settings.load(Map.of(
                "ENV", "development",
                "USAGE_ENABLED", "false",
                "USAGE_FLUSH_INTERVAL_MS", "250",
                "USAGE_BATCH_SIZE", "50",
                "USAGE_QUEUE_CAPACITY", "1024",
                "USAGE_WINDOW_SECONDS", "30"), null);
        assertEquals(false, custom.usage.enabled);
        assertEquals(250, custom.usage.flushIntervalMs);
        assertEquals(50, custom.usage.batchSize);
        assertEquals(1024, custom.usage.queueCapacity);
        assertEquals(30, custom.usage.windowSeconds);
    }

    @Test
    void invalidValuesFailFast() {
        assertInvalid("USAGE_FLUSH_INTERVAL_MS", "9", "USAGE_FLUSH_INTERVAL_MS");
        assertInvalid("USAGE_BATCH_SIZE", "0", "USAGE_BATCH_SIZE");
        assertInvalid("USAGE_QUEUE_CAPACITY", "0", "USAGE_QUEUE_CAPACITY");
        assertInvalid("USAGE_WINDOW_SECONDS", "0", "USAGE_WINDOW_SECONDS");
    }

    private static void assertInvalid(String key, String value, String expectedFragment) {
        Settings.SettingsError e = assertThrows(Settings.SettingsError.class,
                () -> Settings.load(Map.of("ENV", "development", key, value), null));
        assertTrue(e.getMessage().contains(expectedFragment), e.getMessage());
    }
}
