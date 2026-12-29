package io.github.paopaonb666.agentbase.memory.embeddings;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 单条查询向量的有界 LRU + TTL 缓存（perf B3），装饰任意
 * {@link EmbeddingClient}。
 *
 * <p>只缓存 {@code len(texts) == 1} 的调用（召回 / 工具路由 / few-shot /
 * 画像等查询侧）；批量摄取原样透传。键 = {@code model + ":" + sha256(text[:MAX_INPUT_CHARS])}
 * ——键里不落原文；失败（返回 null）不入缓存；并发同键共享一次远端调用；
 * 返回副本防调用方污染缓存；{@code dims}/{@code probe} 委托给被装饰方。
 */
public final class CachedEmbedding implements EmbeddingClient {

    private static final Logger LOG = LoggerFactory.getLogger(CachedEmbedding.class);

    /** 单条查询向量缓存 TTL（秒）：模型不变时同文本向量不变，TTL 只防提供方静默换版本。 */
    public static final double TTL_SECONDS = 3600.0;

    private static final class Entry {
        final long expiresAtNanos;
        final List<Float> vector;

        Entry(long expiresAtNanos, List<Float> vector) {
            this.expiresAtNanos = expiresAtNanos;
            this.vector = vector;
        }
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private final EmbeddingClient inner;
    private final String model;
    private final int maxEntries;
    private final long ttlNanos;
    private final LongSupplier clock;
    private final io.github.paopaonb666.agentbase.extensions.redissvc.RedisService redis;
    private final double redisTtlSeconds;
    private final Object lock = new Object();
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<String, CompletableFuture<List<Float>>> inflight = new LinkedHashMap<>();
    private long hits = 0;
    private long misses = 0;
    private long redisHits = 0;
    private long redisMisses = 0;
    private long redisErrors = 0;

    public CachedEmbedding(EmbeddingClient inner, String model, int maxEntries) {
        this(inner, model, maxEntries, TTL_SECONDS, System::nanoTime, null, TTL_SECONDS);
    }

    public CachedEmbedding(EmbeddingClient inner, String model, int maxEntries,
                           double ttlSeconds, LongSupplier clock) {
        this(inner, model, maxEntries, ttlSeconds, clock, null, ttlSeconds);
    }

    public CachedEmbedding(EmbeddingClient inner, String model, int maxEntries,
                           double ttlSeconds, LongSupplier clock,
                           io.github.paopaonb666.agentbase.extensions.redissvc.RedisService redis,
                           double redisTtlSeconds) {
        this.inner = inner;
        this.model = model == null ? "" : model;
        this.maxEntries = Math.max(1, maxEntries);
        this.ttlNanos = (long) (ttlSeconds * 1_000_000_000.0);
        this.clock = clock == null ? System::nanoTime : clock;
        this.redis = redis;
        this.redisTtlSeconds = redisTtlSeconds > 0 ? redisTtlSeconds : TTL_SECONDS;
    }

    public long hits() {
        synchronized (lock) {
            return hits;
        }
    }

    public long misses() {
        synchronized (lock) {
            return misses;
        }
    }

    public long redisHits() {
        synchronized (lock) {
            return redisHits;
        }
    }

    public long redisMisses() {
        synchronized (lock) {
            return redisMisses;
        }
    }

    public long redisErrors() {
        synchronized (lock) {
            return redisErrors;
        }
    }

    /** TTL ±10% 抖动（WP1 条目 40）：避免多实例整点集中过期。 */
    public static long jitteredTtlSeconds(double baseSeconds, double randomUnit) {
        double unit = Math.max(0.0, Math.min(1.0, randomUnit));
        return Math.max(1L, Math.round(baseSeconds * (0.9 + 0.2 * unit)));
    }

    @Override
    public Integer dims() {
        return inner.dims();
    }

    @Override
    public boolean probe() {
        return inner.probe();
    }

    @Override
    public List<List<Float>> embed(List<String> texts) {
        if (texts == null || texts.size() != 1) {
            return inner.embed(texts);
        }
        String text = Embeddings.truncateCodePoints(texts.get(0), Embeddings.MAX_INPUT_CHARS);
        String digest = sha256Hex(text);
        String key = model + ":" + digest;
        long now = clock.getAsLong();
        synchronized (lock) {
            Entry cached = entries.get(key);
            if (cached != null) {
                if (now < cached.expiresAtNanos) {
                    hits++;
                    io.github.paopaonb666.agentbase.extensions.Metrics.cache().hit("embedding");
                    return List.of(new ArrayList<>(cached.vector));
                }
                entries.remove(key);
            }
        }
        String lockKey = null;
        if (redis != null) {
            List<Float> redisVector = redisGet(digest);
            if (redisVector != null) {
                storeLocal(key, redisVector);
                synchronized (lock) {
                    hits++;
                }
                io.github.paopaonb666.agentbase.extensions.Metrics.cache().hit("embedding");
                return List.of(new ArrayList<>(redisVector));
            }
            lockKey = io.github.paopaonb666.agentbase.core.RedisKeys.embeddingLock(digest);
            boolean acquired = false;
            try {
                acquired = redis.setNx(lockKey, "1", 10);
            } catch (RuntimeException e) {
                noteRedisError("重建锁失败（直接回源）", e);
            }
            if (!acquired) {
                lockKey = null;
                for (int i = 0; i < 5; i++) {
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    List<Float> waited = redisGet(digest);
                    if (waited != null) {
                        storeLocal(key, waited);
                        synchronized (lock) {
                            hits++;
                        }
                        io.github.paopaonb666.agentbase.extensions.Metrics.cache().hit("embedding");
                        return List.of(new ArrayList<>(waited));
                    }
                }
            }
        }
        synchronized (lock) {
            misses++;
        }
        io.github.paopaonb666.agentbase.extensions.Metrics.cache().miss("embedding");
        final String fetchLockKey = lockKey;
        CompletableFuture<List<Float>> future;
        boolean owner = false;
        synchronized (lock) {
            future = inflight.get(key);
            if (future == null) {
                future = new CompletableFuture<>();
                inflight.put(key, future);
                owner = true;
            }
        }
        if (owner) {
            List<Float> vector = null;
            try {
                vector = fetch(key, digest, text, fetchLockKey);
            } finally {
                future.complete(vector);
                synchronized (lock) {
                    inflight.remove(key);
                }
            }
        }
        try {
            List<Float> result = future.get();
            return result == null ? null : List.of(new ArrayList<>(result));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException e) {
            return null;
        }
    }

    private void storeLocal(String key, List<Float> vector) {
        long now = clock.getAsLong();
        synchronized (lock) {
            entries.put(key, new Entry(now + ttlNanos, new ArrayList<>(vector)));
            while (entries.size() > maxEntries) {
                Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator();
                it.next();
                it.remove();
            }
        }
    }

    private List<Float> redisGet(String digest) {
        if (redis == null) {
            return null;
        }
        try {
            String raw = redis.get(io.github.paopaonb666.agentbase.core.RedisKeys.embedding(model, digest));
            if (raw == null || raw.isEmpty()) {
                synchronized (lock) {
                    redisMisses++;
                }
                return null;
            }
            com.fasterxml.jackson.databind.JsonNode node = JSON.readTree(raw);
            if (!node.isArray() || node.isEmpty()) {
                return null;
            }
            List<Float> vector = new ArrayList<>(node.size());
            for (com.fasterxml.jackson.databind.JsonNode item : node) {
                vector.add((float) item.asDouble());
            }
            synchronized (lock) {
                redisHits++;
            }
            return vector;
        } catch (RuntimeException | java.io.IOException e) {
            noteRedisError("缓存读取失败（回退本地/远端）", e);
            return null;
        }
    }

    private void storeRedis(String digest, List<Float> vector) {
        if (redis == null) {
            return;
        }
        long ttl = jitteredTtlSeconds(redisTtlSeconds, ThreadLocalRandom.current().nextDouble());
        try {
            redis.setEx(io.github.paopaonb666.agentbase.core.RedisKeys.embedding(model, digest),
                    JSON.writeValueAsString(vector), ttl);
        } catch (RuntimeException | java.io.IOException e) {
            noteRedisError("缓存写回失败（下轮重建）", e);
        }
    }

    private void noteRedisError(String message, Exception e) {
        synchronized (lock) {
            redisErrors++;
        }
        io.github.paopaonb666.agentbase.extensions.Metrics.cache().error("embedding");
        LOG.warn("memory: Redis embedding " + message, e);
    }

    private List<Float> fetch(String key, String digest, String text, String lockKey) {
        try {
            List<List<Float>> vectors;
            try {
                vectors = inner.embed(List.of(text));
            } catch (RuntimeException e) {
                LOG.warn("memory: embedding 调用异常（不入缓存）", e);
                return null;
            }
            if (vectors == null || vectors.isEmpty() || vectors.get(0) == null) {
                return null;
            }
            List<Float> vector = new ArrayList<>(vectors.get(0));
            storeLocal(key, vector);
            storeRedis(digest, vector);
            return vector;
        } finally {
            if (lockKey != null && redis != null) {
                try {
                    redis.delete(lockKey);
                } catch (RuntimeException e) {
                    LOG.warn("memory: embedding 重建锁释放失败（TTL 兜底）", e);
                }
            }
        }
    }

    private static String sha256Hex(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16))
                        .append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
