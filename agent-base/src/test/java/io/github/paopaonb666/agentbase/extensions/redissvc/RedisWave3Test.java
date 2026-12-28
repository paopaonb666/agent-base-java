package io.github.paopaonb666.agentbase.extensions.redissvc;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.paopaonb666.agentbase.core.RedisKeys;
import io.github.paopaonb666.agentbase.extensions.Metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** WP1 Redis 原语：令牌桶、pipeline、键规范与指标。 */
class RedisWave3Test {

    @Test
    void tokenBucketAllowsBurstThenRefillsOverTime() {
        FakeRedisService redis = new FakeRedisService();
        String key = RedisKeys.rateLimit("/v1/agents/chat/invoke", "alice");
        assertTrue(redis.rateLimitAllow(key, 1.0, 2, 100.0, 60));
        assertTrue(redis.rateLimitAllow(key, 1.0, 2, 100.0, 60));
        assertFalse(redis.rateLimitAllow(key, 1.0, 2, 100.0, 60), "桶空后拒绝");
        assertTrue(redis.rateLimitAllow(key, 1.0, 2, 101.0, 60), "1 秒补充 1 个令牌");
        assertFalse(redis.rateLimitAllow(key, 1.0, 2, 101.0, 60));
        assertTrue(redis.rateLimitAllow(key, 1.0, 2, 105.0, 60), "补充不超过桶容量");
        redis.expireImmediately(key + ":tokens");
        redis.expireImmediately(key + ":ts");
        assertTrue(redis.rateLimitAllow(key, 1.0, 2, 200.0, 60), "TTL 过期后重置满桶");
    }

    @Test
    void pipelineBatchesCommandsAndReturnsOrderedResults() {
        FakeRedisService redis = new FakeRedisService();
        RedisService.RedisPipeline pipeline = redis.pipeline();
        pipeline.setEx("p:a", "1", 60)
                .setNx("p:b", "2", 60)
                .setNx("p:b", "3", 60)
                .get("p:a")
                .get("p:b")
                .delete("p:a", "p:missing");
        List<Object> results = pipeline.execute();
        assertEquals(6, results.size());
        assertNull(results.get(0), "setEx 无返回值（fake 口径）");
        assertEquals(Boolean.TRUE, results.get(1));
        assertEquals(Boolean.FALSE, results.get(2));
        assertEquals("1", results.get(3));
        assertEquals("2", results.get(4));
        assertEquals(1L, results.get(5));
        assertNull(redis.get("p:a"));
        assertEquals("2", redis.get("p:b"));
    }

    @Test
    void redisKeysFollowNamingConvention() {
        assertEquals("nonce:u1:n1", RedisKeys.nonce("u1", "n1"));
        assertEquals("lock:run:chat:t1", RedisKeys.runLock("chat:t1"));
        assertEquals("lock:tree:chat:t1", RedisKeys.treeLock("chat:t1"));
        assertEquals("snap:chat:t1/u1/chat", RedisKeys.snapshot("u1", "chat", "chat:t1"));
        assertEquals("snap:chat:t1/u1/chat/sum", RedisKeys.snapshot("u1", "chat", "chat:t1", "sum"));
        assertEquals("sse:chat:t1", RedisKeys.sseChannel("chat:t1"));
        assertEquals("emb:m1:abc", RedisKeys.embedding("m1", "abc"));
        assertEquals("lock:emb:abc", RedisKeys.embeddingLock("abc"));
        assertEquals("rl:/v1/agents/chat/invoke:alice",
                RedisKeys.rateLimit("/v1/agents/chat/invoke", "alice"));
        assertEquals("idem:k1", RedisKeys.idempotency("k1"));
        assertEquals("idem:u1:k1", RedisKeys.idempotency("k1", "u1"));
        assertEquals("idem:k1", RedisKeys.idempotency("k1", ""));
    }

    @Test
    void serverRedisCacheAndLockMetricsRender() {
        Metrics.CounterMetrics counters = new Metrics.CounterMetrics();
        counters.inc("rate_limit_rejected_total");
        counters.add("rate_limit_rejected_total", 2);
        assertEquals(3, counters.get("rate_limit_rejected_total"));
        assertEquals(0, counters.get("missing"));
        assertTrue(counters.render().contains("rate_limit_rejected_total 3"));
        assertEquals("", new Metrics.CounterMetrics().render());

        Metrics.RedisMetrics redis = new Metrics.RedisMetrics();
        redis.observe("get", 0.01, true);
        redis.observe("get", 0.02, true);
        redis.observe("set", 0.03, false);
        String redisText = redis.render();
        assertTrue(redisText.contains("redis_commands_total{cmd=\"get\",status=\"ok\"} 2"));
        assertTrue(redisText.contains("redis_commands_total{cmd=\"set\",status=\"error\"} 1"));
        assertTrue(redisText.contains("redis_command_duration_seconds_sum{cmd=\"get\"} 0.030000"));
        assertTrue(redisText.contains("redis_command_duration_seconds_count{cmd=\"get\"} 2"));
        assertEquals("", new Metrics.RedisMetrics().render());

        Metrics.CacheMetrics cache = new Metrics.CacheMetrics();
        cache.hit("embedding");
        cache.miss("embedding");
        cache.error("embedding");
        String cacheText = cache.render();
        assertTrue(cacheText.contains("cache_hits_total{cache=\"embedding\"} 1"));
        assertTrue(cacheText.contains("cache_misses_total{cache=\"embedding\"} 1"));
        assertTrue(cacheText.contains("cache_errors_total{cache=\"embedding\"} 1"));
        assertEquals("", new Metrics.CacheMetrics().render());

        Metrics.LockMetrics locks = new Metrics.LockMetrics();
        locks.observeWait("run", 0.25);
        locks.timeout("run");
        String lockText = locks.render();
        assertTrue(lockText.contains("lock_wait_seconds_sum{lock=\"run\"} 0.250000"));
        assertTrue(lockText.contains("lock_wait_seconds_count{lock=\"run\"} 1"));
        assertTrue(lockText.contains("lock_timeouts_total{lock=\"run\"} 1"));
        assertEquals("", new Metrics.LockMetrics().render());
    }

    @Test
    void fakeRedisPingFailureAndClose() {
        FakeRedisService redis = new FakeRedisService();
        redis.ping();
        redis.failPing = true;
        try {
            redis.ping();
            throw new AssertionError("expected ping failure");
        } catch (IllegalStateException expected) {
            assertNotNull(expected.getMessage());
        }
        redis.close();
        assertTrue(redis.closed);
    }
}
