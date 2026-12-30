package io.github.paopaonb666.agentbase.extensions.redissvc;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * 手写 Redis 替身（ADR-012 Java 对等移植测试用）：内存 map + TTL 记账 +
 * 队列 Pub/Sub。与 {@link RedisService} 同一原语面（含键前缀与锁 token
 * 语义），消费方（成本计数 / nonce / 分布式锁 / 快照缓存 / SSE 镜像）的
 * 核心测试不需要真实 Redis；真连语义走需要本地 Redis 的集成测试
 * （{@link RedisServiceIntegrationTest}，无 Redis 时自跳过）。
 *
 * <p>对齐 Python {@code tests/fakes.py::FakeRedisService} 的语义面：
 * 键前缀、TTL 过期惰性回收（{@code _alive} 惯例）、锁 token 错配不释放、
 * publish 扇出到全部订阅者队列。
 */
public class FakeRedisService implements RedisService {

    private final String prefix;
    /** 全键（含前缀）→ 值。 */
    private final Map<String, String> data = new HashMap<>();
    /** 全键（含前缀）→ ZSET member→score（SSE 订阅配额测试用）。 */
    private final Map<String, Map<String, Double>> zsets = new LinkedHashMap<>();
    /** 全键 → 过期时刻（毫秒单调钟）；无记录 = 永不过期。 */
    private final Map<String, Long> expiry = new HashMap<>();
    /** 前缀化频道 → 订阅者队列（publish 扇出）。 */
    private final Map<String, List<LinkedBlockingQueue<String>>> channels = new LinkedHashMap<>();
    /** 置 true 后 ping 抛错（/health 的 error 分支与失败路径测试）。 */
    public boolean failPing = false;
    public boolean closed = false;
    /** 锁 token 发放计数（测试断言用）。 */
    public int lockTokensIssued = 0;

    public FakeRedisService() {
        this("agent_base:");
    }

    public FakeRedisService(String keyPrefix) {
        this.prefix = keyPrefix;
    }

    // -- 测试辅助 -----------------------------------------------------------

    /** 快进 TTL：把指定键的过期时刻提前（模拟时间流逝，避免真实 sleep）。 */
    public void expireImmediately(String key) {
        expiry.put(prefix + key, 0L);
    }

    /** 查看原始值（含过期判定；测试断言用）。 */
    public String peek(String key) {
        return alive(prefix + key) ? data.get(prefix + key) : null;
    }

    private boolean alive(String fullKey) {
        Long expireAt = expiry.get(fullKey);
        if (expireAt != null && expireAt <= System.nanoTime() / 1_000_000L) {
            data.remove(fullKey);
            expiry.remove(fullKey);
            return false;
        }
        return data.containsKey(fullKey);
    }

    private String k(String key) {
        return prefix + key;
    }

    // -- RedisService 原语面 -------------------------------------------------

    @Override
    public void ping() {
        if (failPing) {
            throw new IllegalStateException("fake redis: ping failed (failPing=true)");
        }
    }

    @Override
    public String get(String key) {
        String full = k(key);
        return alive(full) ? data.get(full) : null;
    }

    @Override
    public void setEx(String key, String value, long ttlSeconds) {
        String full = k(key);
        data.put(full, value);
        expiry.put(full, System.nanoTime() / 1_000_000L + Math.max(ttlSeconds, 0) * 1000L);
    }

    @Override
    public boolean setNx(String key, String value, long ttlSeconds) {
        String full = k(key);
        if (alive(full)) {
            return false;
        }
        data.put(full, value);
        expiry.put(full, System.nanoTime() / 1_000_000L + Math.max(ttlSeconds, 0) * 1000L);
        return true;
    }

    @Override
    public long delete(String... keys) {
        long removed = 0;
        for (String key : keys) {
            String full = k(key);
            if (data.remove(full) != null) {
                expiry.remove(full);
                removed++;
            }
        }
        return removed;
    }

    @Override
    public long deletePrefix(String prefixKey) {
        List<String> matched = new ArrayList<>();
        for (String full : data.keySet()) {
            if (full.startsWith(prefix + prefixKey)) {
                matched.add(full);
            }
        }
        for (String full : matched) {
            data.remove(full);
            expiry.remove(full);
        }
        return matched.size();
    }

    @Override
    public double incrByFloat(String key, double amount) {
        String full = k(key);
        double current = alive(full) ? Double.parseDouble(data.get(full)) : 0.0;
        current += amount;
        data.put(full, Double.toString(current));
        return current;
    }

    @Override
    public void incrByFloatWithTtl(String key, double amount, long ttlSeconds) {
        incrByFloat(key, amount);
        expire(key, ttlSeconds);
    }

    @Override
    public void expire(String key, long ttlSeconds) {
        String full = k(key);
        if (data.containsKey(full)) {
            expiry.put(full, System.nanoTime() / 1_000_000L + Math.max(ttlSeconds, 0) * 1000L);
        }
    }

    @Override
    public long publish(String channel, String message) {
        List<LinkedBlockingQueue<String>> subscribers = channels.get(k(channel));
        if (subscribers == null) {
            return 0;
        }
        for (LinkedBlockingQueue<String> q : List.copyOf(subscribers)) {
            q.offer(message);
        }
        return subscribers.size();
    }

    @Override
    public PubSubSubscription subscribe(String channel) {
        LinkedBlockingQueue<String> q = new LinkedBlockingQueue<>();
        channels.computeIfAbsent(k(channel), c -> new ArrayList<>()).add(q);
        return new PubSubSubscription() {
            @Override
            public String nextMessage(long timeoutSeconds) {
                try {
                    return q.poll(timeoutSeconds * 1000L, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }

            @Override
            public void close() {
                List<LinkedBlockingQueue<String>> subs = channels.get(k(channel));
                if (subs != null) {
                    subs.remove(q);
                }
            }
        };
    }

    @Override
    public String acquireLock(String key, long ttlSeconds, double acquireTimeoutSeconds) {
        lockTokensIssued++;
        String token = "fake-token-" + lockTokensIssued;
        if (setNx(key, token, ttlSeconds)) {
            return token;
        }
        // 带等待的抢锁：轮询到超时（真实实现 50ms 间隔；fake 用短间隔快速自旋，
        // 由测试显式控制释放/TTL，避免真实 sleep 拖慢套件）。
        long deadline = System.nanoTime() + (long) (acquireTimeoutSeconds * 1_000_000_000L);
        while (System.nanoTime() < deadline) {
            if (setNx(key, token, ttlSeconds)) {
                return token;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    @Override
    public boolean renewLock(String key, String token, long ttlSeconds) {
        String full = k(key);
        if (token == null || !token.equals(get(key))) {
            return false;
        }
        expiry.put(full, System.nanoTime() / 1_000_000L + Math.max(ttlSeconds, 0) * 1000L);
        return true;
    }

    @Override
    public boolean releaseLock(String key, String token) {
        String full = k(key);
        return token != null && token.equals(data.get(full)) && delete(key) == 1;
    }

    @Override
    public boolean rateLimitAllow(String key, double ratePerSecond, int burst,
                                  double nowSeconds, long ttlSeconds) {
        String tokensKey = k(key) + ":tokens";
        String tsKey = k(key) + ":ts";
        double tokens;
        double ts;
        if (alive(tokensKey) && alive(tsKey)) {
            tokens = Double.parseDouble(data.get(tokensKey));
            ts = Double.parseDouble(data.get(tsKey));
        } else {
            tokens = burst;
            ts = nowSeconds;
        }
        double delta = Math.max(0.0, nowSeconds - ts);
        tokens = Math.min(burst, tokens + delta * ratePerSecond);
        boolean allowed = tokens >= 1.0;
        if (allowed) {
            tokens -= 1.0;
        }
        data.put(tokensKey, Double.toString(tokens));
        data.put(tsKey, Double.toString(nowSeconds));
        expiry.put(tokensKey, System.nanoTime() / 1_000_000L + Math.max(ttlSeconds, 0) * 1000L);
        expiry.put(tsKey, System.nanoTime() / 1_000_000L + Math.max(ttlSeconds, 0) * 1000L);
        return allowed;
    }

    @Override
    public synchronized boolean sseAcquire(String key, String token, long nowMillis,
                                           long expiresAtMillis, int maxPerUser, long keyTtlSeconds) {
        String full = k(key);
        Map<String, Double> members = zsets.computeIfAbsent(full, ignored -> new LinkedHashMap<>());
        members.entrySet().removeIf(e -> e.getValue() <= nowMillis);
        if (members.size() >= maxPerUser) {
            return false;
        }
        members.put(token, (double) expiresAtMillis);
        expiry.put(full, System.nanoTime() / 1_000_000L + Math.max(1, keyTtlSeconds) * 1000L);
        return true;
    }

    @Override
    public synchronized void sseRefresh(String key, String token, long expiresAtMillis, long keyTtlSeconds) {
        String full = k(key);
        Map<String, Double> members = zsets.computeIfAbsent(full, ignored -> new LinkedHashMap<>());
        members.put(token, (double) expiresAtMillis);
        expiry.put(full, System.nanoTime() / 1_000_000L + Math.max(1, keyTtlSeconds) * 1000L);
    }

    @Override
    public synchronized void sseRelease(String key, String token) {
        String full = k(key);
        Map<String, Double> members = zsets.get(full);
        if (members != null) {
            members.remove(token);
            if (members.isEmpty()) {
                zsets.remove(full);
                expiry.remove(full);
            }
        }
    }

    @Override
    public RedisPipeline pipeline() {
        return new RedisPipeline() {
            private final List<Runnable> ops = new ArrayList<>();
            private final List<java.util.function.Supplier<Object>> results = new ArrayList<>();

            @Override
            public RedisPipeline get(String key) {
                ops.add(() -> results.add(() -> FakeRedisService.this.get(key)));
                return this;
            }

            @Override
            public RedisPipeline setEx(String key, String value, long ttlSeconds) {
                ops.add(() -> results.add(() -> {
                    FakeRedisService.this.setEx(key, value, ttlSeconds);
                    return null;
                }));
                return this;
            }

            @Override
            public RedisPipeline setNx(String key, String value, long ttlSeconds) {
                ops.add(() -> results.add(() -> FakeRedisService.this.setNx(key, value, ttlSeconds)));
                return this;
            }

            @Override
            public RedisPipeline delete(String... keys) {
                ops.add(() -> results.add(() -> FakeRedisService.this.delete(keys)));
                return this;
            }

            @Override
            public java.util.List<Object> execute() {
                for (Runnable op : ops) {
                    op.run();
                }
                List<Object> out = new ArrayList<>();
                for (var supplier : results) {
                    out.add(supplier.get());
                }
                return out;
            }
        };
    }

    @Override
    public void close() {
        closed = true;
    }
}
