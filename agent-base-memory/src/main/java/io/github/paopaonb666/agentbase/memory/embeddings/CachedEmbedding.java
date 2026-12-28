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

    private final EmbeddingClient inner;
    private final String model;
    private final int maxEntries;
    private final long ttlNanos;
    private final LongSupplier clock;
    private final Object lock = new Object();
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<String, CompletableFuture<List<Float>>> inflight = new LinkedHashMap<>();
    private long hits = 0;
    private long misses = 0;

    public CachedEmbedding(EmbeddingClient inner, String model, int maxEntries) {
        this(inner, model, maxEntries, TTL_SECONDS, System::nanoTime);
    }

    public CachedEmbedding(EmbeddingClient inner, String model, int maxEntries,
                           double ttlSeconds, LongSupplier clock) {
        this.inner = inner;
        this.model = model == null ? "" : model;
        this.maxEntries = Math.max(1, maxEntries);
        this.ttlNanos = (long) (ttlSeconds * 1_000_000_000.0);
        this.clock = clock == null ? System::nanoTime : clock;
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
        String key = model + ":" + sha256Hex(text);
        long now = clock.getAsLong();
        synchronized (lock) {
            Entry cached = entries.get(key);
            if (cached != null) {
                if (now < cached.expiresAtNanos) {
                    hits++;
                    return List.of(new ArrayList<>(cached.vector));
                }
                entries.remove(key);
            }
            misses++;
        }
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
                vector = fetch(key, text);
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

    private List<Float> fetch(String key, String text) {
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
        long now = clock.getAsLong();
        synchronized (lock) {
            entries.put(key, new Entry(now + ttlNanos, vector));
            while (entries.size() > maxEntries) {
                Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator();
                it.next();
                it.remove();
            }
        }
        return vector;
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
