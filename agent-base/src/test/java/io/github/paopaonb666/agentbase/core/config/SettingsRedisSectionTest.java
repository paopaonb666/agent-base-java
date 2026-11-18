package io.github.paopaonb666.agentbase.core.config;

import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Redis 配置节（ADR-012 Java 对等移植）：env 解析、scheme 白名单、
 * 正值校验、默认值。对齐 Python test_config.py 的 redis 段。
 */
class SettingsRedisSectionTest {

    @Test
    void defaultsMatchPythonContract() {
        Settings s = Settings.load(Map.of(), null);
        assertTrue(s.redis.enabled, "REDIS_ENABLED 默认 true（启用即承诺，与 Python 一致）");
        assertEquals("redis://127.0.0.1:6379/0", s.redis.url);
        assertEquals(3.0, s.redis.socketTimeoutSeconds);
        assertEquals(20, s.redis.poolMaxConnections);
        assertEquals("agent_base:", s.redis.keyPrefix);
        assertEquals(300, s.redis.lockTtlSeconds);
        assertEquals(30.0, s.redis.lockAcquireTimeoutSeconds);
        assertEquals(86400, s.redis.snapshotTtlSeconds);
    }

    @Test
    void redisSectionParsesFromEnv() {
        Settings s = Settings.load(Map.of(
                "REDIS_ENABLED", "false",
                "REDIS_URL", "rediss://cache.example.com:6380/2",
                "REDIS_PASSWORD", "pw-test",
                "REDIS_SOCKET_TIMEOUT_SECONDS", "1.5",
                "REDIS_POOL_MAX_CONNECTIONS", "8",
                "REDIS_KEY_PREFIX", "app1:",
                "REDIS_LOCK_TTL_SECONDS", "120",
                "REDIS_LOCK_ACQUIRE_TIMEOUT_SECONDS", "5.5",
                "REDIS_SNAPSHOT_TTL_SECONDS", "3600"), null);
        assertFalse(s.redis.enabled);
        assertEquals("rediss://cache.example.com:6380/2", s.redis.url);
        assertEquals("pw-test", s.redis.password.value());
        assertEquals(1.5, s.redis.socketTimeoutSeconds);
        assertEquals(8, s.redis.poolMaxConnections);
        assertEquals("app1:", s.redis.keyPrefix);
        assertEquals(120, s.redis.lockTtlSeconds);
        assertEquals(5.5, s.redis.lockAcquireTimeoutSeconds);
        assertEquals(3600, s.redis.snapshotTtlSeconds);
    }

    @Test
    void urlSchemeWhitelistRejectsUnknown() {
        Settings.SettingsError e = assertThrows(Settings.SettingsError.class, () -> Settings.load(
                Map.of("REDIS_URL", "http://127.0.0.1:6379/0"), null));
        assertTrue(e.getMessage().contains("REDIS_URL must start with one of"));
    }

    @Test
    void urlSchemeWhitelistAcceptsKnownSchemes() {
        // redis / rediss / unix 全部通过校验（unix 在装配期拒绝——见
        // RedisServices 的 Java 方案面说明）。
        for (String scheme : new String[]{"redis", "rediss", "unix"}) {
            Settings s = Settings.load(Map.of("REDIS_URL", scheme + "://x"), null);
            assertEquals(scheme + "://x", s.redis.url);
        }
    }

    @Test
    void positiveGuardsRejectNonPositiveAndEmptyPrefix() {
        assertThrows(Settings.SettingsError.class, () -> Settings.load(
                Map.of("REDIS_SOCKET_TIMEOUT_SECONDS", "0"), null));
        assertThrows(Settings.SettingsError.class, () -> Settings.load(
                Map.of("REDIS_POOL_MAX_CONNECTIONS", "0"), null));
        assertThrows(Settings.SettingsError.class, () -> Settings.load(
                Map.of("REDIS_LOCK_TTL_SECONDS", "0"), null));
        assertThrows(Settings.SettingsError.class, () -> Settings.load(
                Map.of("REDIS_LOCK_ACQUIRE_TIMEOUT_SECONDS", "-1"), null));
        assertThrows(Settings.SettingsError.class, () -> Settings.load(
                Map.of("REDIS_SNAPSHOT_TTL_SECONDS", "0"), null));
        assertThrows(Settings.SettingsError.class, () -> Settings.load(
                Map.of("REDIS_KEY_PREFIX", "  "), null));
    }
}
