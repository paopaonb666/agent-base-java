package io.github.paopaonb666.agentbase.memory.embeddings;

import io.github.paopaonb666.agentbase.core.config.Settings;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 单条查询向量缓存（perf B3）：命中不打远端、模型隔离、LRU/TTL、失败不缓存、
 * 批量绕过、并发同键去重、返回副本、probe/dims 委托与工厂开关。
 */
class EmbeddingCacheTest {

    private static final class FakeEmbedding implements EmbeddingClient {
        final AtomicInteger calls = new AtomicInteger();
        final List<String> seen = new ArrayList<>();
        volatile List<List<Float>> response = List.of(List.of(1.0f, 2.0f));
        volatile boolean fail = false;
        volatile CountDownLatch entered;
        volatile CountDownLatch release;

        @Override
        public Integer dims() {
            return 2;
        }

        @Override
        public List<List<Float>> embed(List<String> texts) {
            calls.incrementAndGet();
            synchronized (seen) {
                seen.addAll(texts);
            }
            if (entered != null) {
                entered.countDown();
            }
            if (release != null) {
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (fail) {
                return null;
            }
            return response;
        }

        @Override
        public boolean probe() {
            return true;
        }
    }

    @Test
    void hitDoesNotCallInnerAndReturnsCopy() {
        FakeEmbedding inner = new FakeEmbedding();
        CachedEmbedding cache = new CachedEmbedding(inner, "m1", 4);
        List<List<Float>> first = cache.embed(List.of("hello"));
        assertEquals(List.of(List.of(1.0f, 2.0f)), first);
        first.get(0).set(0, 99.0f);
        List<List<Float>> second = cache.embed(List.of("hello"));
        assertEquals(List.of(List.of(1.0f, 2.0f)), second, "返回副本，调用方修改不污染缓存");
        assertEquals(1, inner.calls.get());
        assertEquals(1, cache.hits());
        assertEquals(1, cache.misses());
    }

    @Test
    void differentTextsAndModelsDoNotShareEntries() {
        FakeEmbedding inner = new FakeEmbedding();
        CachedEmbedding cache = new CachedEmbedding(inner, "m1", 4);
        cache.embed(List.of("a"));
        cache.embed(List.of("b"));
        assertEquals(2, inner.calls.get());
        CachedEmbedding otherModel = new CachedEmbedding(inner, "m2", 4);
        otherModel.embed(List.of("a"));
        assertEquals(3, inner.calls.get(), "键按模型隔离");
    }

    @Test
    void lruEvictsLeastRecentlyUsed() {
        FakeEmbedding inner = new FakeEmbedding();
        CachedEmbedding cache = new CachedEmbedding(inner, "m1", 2);
        cache.embed(List.of("a"));
        cache.embed(List.of("b"));
        cache.embed(List.of("a")); // a 变为最近使用
        cache.embed(List.of("c")); // 淘汰 b
        assertEquals(3, inner.calls.get());
        cache.embed(List.of("a"));
        assertEquals(3, inner.calls.get(), "a 仍在缓存");
        cache.embed(List.of("b"));
        assertEquals(4, inner.calls.get(), "b 已被淘汰");
    }

    @Test
    void ttlExpiryForcesRefetch() {
        FakeEmbedding inner = new FakeEmbedding();
        AtomicLong clock = new AtomicLong(0);
        CachedEmbedding cache = new CachedEmbedding(inner, "m1", 4, 10.0, clock::get);
        cache.embed(List.of("a"));
        clock.set(9_000_000_000L);
        cache.embed(List.of("a"));
        assertEquals(1, inner.calls.get());
        clock.set(11_000_000_000L);
        cache.embed(List.of("a"));
        assertEquals(2, inner.calls.get());
    }

    @Test
    void failureIsNotCached() {
        FakeEmbedding inner = new FakeEmbedding();
        inner.fail = true;
        CachedEmbedding cache = new CachedEmbedding(inner, "m1", 4);
        assertNull(cache.embed(List.of("a")));
        inner.fail = false;
        assertEquals(List.of(List.of(1.0f, 2.0f)), cache.embed(List.of("a")));
        assertEquals(2, inner.calls.get(), "失败不入缓存，恢复后真实重试");
        cache.embed(List.of("a"));
        assertEquals(2, inner.calls.get());
    }

    @Test
    void batchAndEmptyCallsBypassCache() {
        FakeEmbedding inner = new FakeEmbedding();
        inner.response = List.of(List.of(1.0f), List.of(2.0f));
        CachedEmbedding cache = new CachedEmbedding(inner, "m1", 4);
        cache.embed(List.of("a", "b"));
        cache.embed(List.of("a", "b"));
        assertEquals(2, inner.calls.get());
        assertEquals(0, cache.hits());
        assertEquals(0, cache.misses());
        cache.embed(List.of());
        assertEquals(3, inner.calls.get());
    }

    @Test
    void concurrentSameKeySharesOneInnerCall() throws Exception {
        FakeEmbedding inner = new FakeEmbedding();
        inner.entered = new CountDownLatch(1);
        inner.release = new CountDownLatch(1);
        CachedEmbedding cache = new CachedEmbedding(inner, "m1", 4);
        List<List<Float>> first = new ArrayList<>();
        List<List<Float>> second = new ArrayList<>();
        Thread t1 = new Thread(() -> first.addAll(cache.embed(List.of("same"))));
        Thread t2 = new Thread(() -> second.addAll(cache.embed(List.of("same"))));
        t1.start();
        assertTrue(inner.entered.await(3, TimeUnit.SECONDS));
        t2.start();
        Thread.sleep(100);
        inner.release.countDown();
        t1.join(3000);
        t2.join(3000);
        assertEquals(1, inner.calls.get(), "并发同键只打一次远端");
        assertEquals(List.of(List.of(1.0f, 2.0f)), first);
        assertEquals(List.of(List.of(1.0f, 2.0f)), second);
    }

    @Test
    void dimsAndProbeDelegate() {
        FakeEmbedding inner = new FakeEmbedding();
        CachedEmbedding cache = new CachedEmbedding(inner, "m1", 4);
        assertEquals(2, cache.dims());
        assertTrue(cache.probe());
    }

    @Test
    void factoryWrapsOnlyWhenCacheSizePositive() {
        Settings enabled = Settings.load(Map.of(
                "MEMORY_EMBEDDING_ENABLED", "true",
                "MEMORY_EMBEDDING_API_KEY", "sk-test",
                "MEMORY_EMBEDDING_CACHE_SIZE", "2048"), null);
        assertInstanceOf(CachedEmbedding.class, Embeddings.build(enabled));
        Settings disabled = Settings.load(Map.of(
                "MEMORY_EMBEDDING_ENABLED", "true",
                "MEMORY_EMBEDDING_API_KEY", "sk-test",
                "MEMORY_EMBEDDING_CACHE_SIZE", "0"), null);
        assertInstanceOf(Embeddings.OpenAiCompatibleEmbedding.class, Embeddings.build(disabled));
        assertThrows(io.github.paopaonb666.agentbase.core.config.Settings.SettingsError.class,
                () -> Settings.load(Map.of("MEMORY_EMBEDDING_CACHE_SIZE", "-1"), null));
    }
}
