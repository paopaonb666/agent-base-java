package io.github.paopaonb666.agentbase.memory.embeddings;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import io.github.paopaonb666.agentbase.core.RedisKeys;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.extensions.redissvc.RedisService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** CachedEmbedding Redis 二级缓存（WP1 条目 31/111）：命中/回填/锁/故障降级。 */
class CachedEmbeddingRedisTest {

    private static final class FakeEmbedding implements EmbeddingClient {
        final AtomicInteger calls = new AtomicInteger();
        volatile List<List<Float>> response = List.of(List.of(1.5f, 2.5f));

        @Override
        public Integer dims() {
            return 2;
        }

        @Override
        public List<List<Float>> embed(List<String> texts) {
            calls.incrementAndGet();
            return response;
        }

        @Override
        public boolean probe() {
            return true;
        }
    }

    private static final class MapRedis implements RedisService {
        final Map<String, String> data = new HashMap<>();
        boolean failGet;
        boolean failSet;
        boolean failDelete;
        int setNxCalls;

        @Override public void ping() { }
        @Override public String get(String key) {
            if (failGet) throw new IllegalStateException("get failed");
            return data.get(key);
        }
        @Override public void setEx(String key, String value, long ttlSeconds) {
            if (failSet) throw new IllegalStateException("set failed");
            data.put(key, value);
        }
        @Override public boolean setNx(String key, String value, long ttlSeconds) {
            setNxCalls++;
            if (data.containsKey(key)) return false;
            data.put(key, value);
            return true;
        }
        @Override public long delete(String... keys) {
            if (failDelete) throw new IllegalStateException("delete failed");
            long removed = 0;
            for (String key : keys) {
                if (data.remove(key) != null) removed++;
            }
            return removed;
        }
        @Override public long deletePrefix(String prefix) {
            long removed = 0;
            var it = data.keySet().iterator();
            while (it.hasNext()) {
                if (it.next().startsWith(prefix)) { it.remove(); removed++; }
            }
            return removed;
        }
        @Override public double incrByFloat(String key, double amount) { throw new UnsupportedOperationException(); }
        @Override public void expire(String key, long ttlSeconds) { }
        @Override public void incrByFloatWithTtl(String key, double amount, long ttlSeconds) { throw new UnsupportedOperationException(); }
        @Override public long publish(String channel, String message) { return 0; }
        @Override public PubSubSubscription subscribe(String channel) { throw new UnsupportedOperationException(); }
        @Override public String acquireLock(String key, long ttlSeconds, double acquireTimeoutSeconds) { return null; }
        @Override public boolean renewLock(String key, String token, long ttlSeconds) { return false; }
        @Override public boolean releaseLock(String key, String token) { return false; }
        @Override public boolean rateLimitAllow(String key, double ratePerSecond, int burst, double nowSeconds, long ttlSeconds) { return true; }
        @Override public RedisPipeline pipeline() { throw new UnsupportedOperationException(); }
        @Override public void close() { }
    }

    private static String digest(String text) throws Exception {
        byte[] raw = MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (byte b : raw) {
            hex.append(Character.forDigit((b >> 4) & 0xF, 16))
                    .append(Character.forDigit(b & 0xF, 16));
        }
        return hex.toString();
    }

    @Test
    void secondCacheInstanceHitsRedisWithoutInnerCall() throws Exception {
        FakeEmbedding inner = new FakeEmbedding();
        MapRedis redis = new MapRedis();
        CachedEmbedding first = new CachedEmbedding(inner, "m1", 4, 3600.0,
                System::nanoTime, redis, 3600.0);
        assertEquals(List.of(List.of(1.5f, 2.5f)), first.embed(List.of("hello")));
        assertEquals(1, inner.calls.get());
        assertEquals(1, first.redisMisses());
        String key = RedisKeys.embedding("m1", digest("hello"));
        assertNotNull(redis.data.get(key), "回填 Redis 二级缓存");
        assertFalse(redis.data.containsKey(RedisKeys.embeddingLock(digest("hello"))),
                "重建锁应释放");

        CachedEmbedding second = new CachedEmbedding(inner, "m1", 4, 3600.0,
                System::nanoTime, redis, 3600.0);
        assertEquals(List.of(List.of(1.5f, 2.5f)), second.embed(List.of("hello")));
        assertEquals(1, inner.calls.get(), "Redis 命中不打远端");
        assertEquals(1, second.redisHits());
        assertEquals(1, second.hits());
        assertEquals(0, second.misses());
    }

    @Test
    void corruptRedisValueFallsBackAndCountsError() throws Exception {
        FakeEmbedding inner = new FakeEmbedding();
        MapRedis redis = new MapRedis();
        redis.data.put(RedisKeys.embedding("m1", digest("bad")), "not-json");
        CachedEmbedding cache = new CachedEmbedding(inner, "m1", 4, 3600.0,
                System::nanoTime, redis, 3600.0);
        assertEquals(List.of(List.of(1.5f, 2.5f)), cache.embed(List.of("bad")));
        assertEquals(1, inner.calls.get());
        assertEquals(1, cache.redisErrors());
        assertEquals(1, cache.misses());
    }

    @Test
    void redisReadAndWriteFailuresDegradeToInner() {
        FakeEmbedding inner = new FakeEmbedding();
        MapRedis redis = new MapRedis();
        redis.failGet = true;
        redis.failSet = true;
        redis.failDelete = true;
        CachedEmbedding cache = new CachedEmbedding(inner, "m1", 4, 3600.0,
                System::nanoTime, redis, 3600.0);
        assertEquals(List.of(List.of(1.5f, 2.5f)), cache.embed(List.of("x")));
        assertEquals(1, inner.calls.get());
        assertTrue(cache.redisErrors() >= 2, "读/写失败均计数");
        // 本地缓存仍生效。
        cache.embed(List.of("x"));
        assertEquals(1, inner.calls.get());
    }

    @Test
    void emptyRedisArrayIsTreatedAsMiss() throws Exception {
        FakeEmbedding inner = new FakeEmbedding();
        MapRedis redis = new MapRedis();
        redis.data.put(RedisKeys.embedding("m1", digest("empty")), "[]");
        CachedEmbedding cache = new CachedEmbedding(inner, "m1", 4, 3600.0,
                System::nanoTime, redis, 3600.0);
        assertEquals(List.of(List.of(1.5f, 2.5f)), cache.embed(List.of("empty")));
        assertEquals(1, inner.calls.get());
        assertEquals(0, cache.redisHits());
    }

    @Test
    void lockContentionWaitsForPeerThenReadsRedis() throws Exception {
        FakeEmbedding inner = new FakeEmbedding();
        MapRedis redis = new MapRedis();
        String d = digest("contended");
        String lockKey = RedisKeys.embeddingLock(d);
        redis.data.put(lockKey, "1");
        String vectorKey = RedisKeys.embedding("m1", d);
        Thread peer = new Thread(() -> {
            try {
                Thread.sleep(80);
                redis.data.put(vectorKey, "[3.0,4.0]");
                redis.data.remove(lockKey);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        peer.start();
        CachedEmbedding cache = new CachedEmbedding(inner, "m1", 4, 3600.0,
                System::nanoTime, redis, 3600.0);
        List<List<Float>> result = cache.embed(List.of("contended"));
        peer.join(2_000);
        assertEquals(List.of(List.of(3.0f, 4.0f)), result, "等锁期间命中同伴回填结果");
        assertEquals(0, inner.calls.get());
        assertEquals(1, cache.redisHits());
    }

    @Test
    void jitteredTtlStaysWithinTenPercentAndAtLeastOne() {
        assertEquals(90L, CachedEmbedding.jitteredTtlSeconds(100.0, 0.0));
        assertEquals(100L, CachedEmbedding.jitteredTtlSeconds(100.0, 0.5));
        assertEquals(110L, CachedEmbedding.jitteredTtlSeconds(100.0, 1.0));
        assertEquals(90L, CachedEmbedding.jitteredTtlSeconds(100.0, -5.0));
        assertEquals(110L, CachedEmbedding.jitteredTtlSeconds(100.0, 5.0));
        assertEquals(1L, CachedEmbedding.jitteredTtlSeconds(0.1, 0.0));
    }

    @Test
    void factoryPassesRedisToCachedEmbedding() {
        Settings enabled = Settings.load(Map.of(
                "MEMORY_EMBEDDING_ENABLED", "true",
                "MEMORY_EMBEDDING_API_KEY", "sk-test",
                "MEMORY_EMBEDDING_CACHE_SIZE", "16"), null);
        assertInstanceOf(CachedEmbedding.class, Embeddings.build(enabled, new MapRedis()));
        assertInstanceOf(Embeddings.NullEmbedding.class, Embeddings.build(Settings.load(Map.of(
                "MEMORY_EMBEDDING_ENABLED", "false"), null), new MapRedis()));
    }

    @Test
    void nullAndEmptyResponsesAreNotCached() {
        FakeEmbedding inner = new FakeEmbedding();
        inner.response = null;
        CachedEmbedding cache = new CachedEmbedding(inner, "m1", 4);
        assertNull(cache.embed(List.of("a")));
        inner.response = List.of();
        assertNull(cache.embed(List.of("a")));
        inner.response = List.of(List.of(1.0f));
        assertEquals(List.of(List.of(1.0f)), cache.embed(List.of("a")));
        assertEquals(3, inner.calls.get());
    }
}
