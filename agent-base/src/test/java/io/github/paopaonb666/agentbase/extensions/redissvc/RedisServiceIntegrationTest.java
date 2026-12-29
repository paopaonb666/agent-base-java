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

    @Test
    void incrByFloatWithTtlAlwaysLeavesATtlUnderConcurrency() throws Exception {
        // 审查 F-09：并发 incrByFloatWithTtl 后键必须有 TTL（MULTI/EXEC 原子
        // 投递——修复前 autoFlush 翻转在并发交错下会留下「累加了但无 TTL」的
        // 永生键窗口）。
        RedisService redis = assumeRedisUp();
        try {
            String key = "it:ttl:" + System.nanoTime();
            int threads = 4;
            int perThread = 200;
            Thread[] workers = new Thread[threads];
            for (int t = 0; t < threads; t++) {
                workers[t] = new Thread(() -> {
                    for (int i = 0; i < perThread; i++) {
                        redis.incrByFloatWithTtl(key, 0.5, 120);
                    }
                });
                workers[t].start();
            }
            for (Thread w : workers) {
                w.join();
            }
            assertEquals(threads * perThread * 0.5,
                    Double.parseDouble(redis.get(key)), 1e-9);
            assertTrue(redis instanceof LettuceRedisService, "本用例锁 Lettuce 实现");
            long ttl = ((LettuceRedisService) redis).ttlForTest(key);
            assertTrue(ttl > 0, "并发后键必须带 TTL（实测 ttl=" + ttl + "）");
            redis.delete(key);
        } finally {
            redis.close();
        }
    }

    @Test
    void subscriptionCloseIsIndependentPerConnection() throws Exception {
        // 审查 F-08：每订阅独占连接——关掉一个订阅不影响另一个（修复前共享
        // Pub/Sub 连接被单个 close 整体关闭，其余订阅静默失联）。
        RedisService redis = assumeRedisUp();
        try {
            RedisService.PubSubSubscription s1 = redis.subscribe("it:ind-1");
            RedisService.PubSubSubscription s2 = redis.subscribe("it:ind-2");
            Thread.sleep(300);
            s1.close();
            Thread.sleep(200);
            // s1 已关、s2 仍在：发布能收到 s2 的确认（共享连接实现里 receivers
            // 会因 s2 连接被杀而恒 0）。
            long receivers = redis.publish("it:ind-2", "after-s1-close");
            assertNotEquals(0, receivers, "s1 关闭后 s2 仍在线");
            assertTrue(s2.nextMessage(2) != null, "s2 仍能收到消息");
            s2.close();
        } finally {
            redis.close();
        }
    }

    @Test
    void deletePrefixEscapesGlobMetacharacters() {
        // 审查 F-11：prefixKey 含 glob 元字符时按字面前缀删除（不扩大范围）。
        RedisService redis = assumeRedisUp();
        try {
            String unique = String.valueOf(System.nanoTime());
            String victim = "it:g" + unique + "* literal";
            String bystander = "it:g" + unique + "X-target";
            redis.setEx(victim, "v", 60);
            redis.setEx(bystander, "v", 60);
            // 删除前缀 "it:g{unique}*"：glob 转义后 * 是字面字符——只删
            // 名字里真带 * 的键，X-target 不得被波及。
            assertTrue(redis.deletePrefix("it:g" + unique + "*") >= 1);
            assertNull(redis.get(victim));
            assertEquals("v", redis.get(bystander), "glob 元字符不得扩大删除范围");
            redis.delete(bystander);
        } finally {
            redis.close();
        }
    }

    @Test
    void streamXaddAndXreadReplayFromZeroOnRealRedis() {
        RedisService redis = assumeRedisUp();
        try {
            String key = "it:stream:" + System.nanoTime();
            java.util.Map<String, String> first = new java.util.LinkedHashMap<>();
            first.put("type", "step");
            first.put("data", "{\"name\":\"chat\"}");
            java.util.Map<String, String> second = new java.util.LinkedHashMap<>();
            second.put("type", "done");
            second.put("data", "{\"type\":\"done\"}");
            String id1 = redis.xadd(key, first, 100, 60);
            String id2 = redis.xadd(key, second, 100, 60);
            assertTrue(id1 != null && !id1.isEmpty());
            assertTrue(id2 != null && !id2.isEmpty());
            java.util.List<RedisService.StreamEntry> entries = redis.xread(key, "0-0", 100, 200L);
            assertEquals(2, entries.size(), "XREAD 0-0 必须回放全部 stream 条目");
            assertEquals(id1, entries.get(0).id());
            assertEquals("step", entries.get(0).fields().get("type"));
            assertEquals(id2, entries.get(1).id());
            assertEquals("done", entries.get(1).fields().get("type"));
            assertEquals(1, redis.xread(key, id1, 100, 200L).size());
            redis.delete(key);
        } finally {
            redis.close();
        }
    }
}
