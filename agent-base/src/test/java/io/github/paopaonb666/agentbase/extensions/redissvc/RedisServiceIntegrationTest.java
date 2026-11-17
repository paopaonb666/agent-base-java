package io.github.paopaonb666.agentbase.extensions.redissvc;

import java.util.Map;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import io.github.paopaonb666.agentbase.core.config.Settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真连 Redis 的集成门（ADR-012 真连语义）：本机 6379 无 Redis 时整类自跳过
 * （assumeTrue），有 Redis 的环境（Phase 4 联检 / 带 redis 服务容器的 CI）
 * 全量运行并给 Lettuce 实现供覆盖率。默认地址可用 REDIS_URL 覆盖。
 */
class RedisServiceIntegrationTest {

    private static RedisService assumeRedisUp() {
        Settings s = Settings.load(Map.of(
                "REDIS_ENABLED", "true",
                "REDIS_URL", System.getenv().getOrDefault("REDIS_URL", "redis://127.0.0.1:6379/0"),
                "REDIS_SOCKET_TIMEOUT_SECONDS", "2"), null);
        try {
            RedisService redis = RedisServices.build(s);
            Assumptions.assumeTrue(redis != null, "local redis");
            return redis;
        } catch (RedisService.RedisServiceError e) {
            Assumptions.assumeTrue(false, "redis unreachable, skipping integration: " + e.getMessage());
            return null; // 不可达
        }
    }

    @Test
    void roundTripSetGetDelete() {
        RedisService redis = assumeRedisUp();
        try {
            String key = "it:" + System.nanoTime();
            assertNull(redis.get(key));
            redis.setEx(key, "v1", 60);
            assertEquals("v1", redis.get(key));
            redis.expire(key, 120);
            assertEquals(1, redis.delete(key));
            assertNull(redis.get(key));
        } finally {
            redis.close();
        }
    }

    @Test
    void setNxTtlAndLockSemanticsOnRealRedis() {
        RedisService redis = assumeRedisUp();
        try {
            String key = "it:lock:" + System.nanoTime();
            String token = redis.acquireLock(key, 60, 0.5);
            assertTrue(token != null && !token.isEmpty());
            assertNull(redis.acquireLock(key, 60, 0.1), "真连上同样互斥");
            assertFalse(redis.releaseLock(key, "wrong-token"), "token 错配不释放");
            assertTrue(redis.releaseLock(key, token), "compare-and-delete 生效");
            assertNull(redis.get(key));
        } finally {
            redis.close();
        }
    }

    @Test
    void incrByFloatAndPrefixDeleteOnRealRedis() {
        RedisService redis = assumeRedisUp();
        try {
            String key = "it:counter:" + System.nanoTime();
            assertEquals(1.5, redis.incrByFloat(key, 1.5));
            assertEquals(2.0, redis.incrByFloat(key, 0.5));
            redis.setEx("it:purge:" + System.nanoTime(), "x", 60);
            assertTrue(redis.deletePrefix("it:") >= 2, "SCAN+DEL 清掉本测试全部键");
            assertNull(redis.get(key));
        } finally {
            redis.close();
        }
    }

    @Test
    void publishSubscribeOnRealRedis() throws Exception {
        RedisService redis = assumeRedisUp();
        try {
            RedisService.PubSubSubscription sub = redis.subscribe("it:mirror");
            // 订阅生效需要一点时间（SUBSCRIBE 注册异步）。
            Thread.sleep(300);
            long receivers = redis.publish("it:mirror", "hello-" + System.nanoTime());
            assertNotEquals(0, receivers, "至少本订阅者在线");
            assertEquals(sub.nextMessage(2) != null, true, "轮询收到镜像消息");
            sub.close();
        } finally {
            redis.close();
        }
    }
}
