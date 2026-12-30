package io.github.paopaonb666.agentbase.extensions.redissvc;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import io.lettuce.core.RedisClient;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanIterator;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.SetArgs;
import io.lettuce.core.StreamMessage;
import io.lettuce.core.XAddArgs;
import io.lettuce.core.XReadArgs;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.pubsub.RedisPubSubAdapter;
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection;

import io.github.paopaonb666.agentbase.core.config.Settings;

/**
 * {@link RedisService} 的 Lettuce 同步实现（ADR-012 Java 对等移植）。
 *
 * <p>线程模型：命令走单条共享连接（Lettuce 同步连接线程安全，等价 Python
 * redis-py 连接池的串行化语义）；每条 {@link RedisService#subscribe} 占一条
 * 独立 Pub/Sub 连接，数量受 {@code REDIS_POOL_MAX_CONNECTIONS} 约束（订阅
 * 是常驻连接，命令共享一条——与 Python「池上限」的语义对齐面在订阅数）。
 *
 * <p>不直接 new：经 {@link RedisServices#build} 装配（握手 fail-fast）。
 */
final class LettuceRedisService implements RedisService {

    /**
     * 安全释放锁（compare-and-delete）：只有 token 匹配（锁仍归本持有者）
     * 才删除——防止删掉 TTL 过期后他人已抢到的锁。对齐 Python
     * {@code _RELEASE_LOCK_LUA}。
     */
    private static final String RELEASE_LOCK_LUA = """
            if redis.call('get', KEYS[1]) == ARGV[1] then
                return redis.call('del', KEYS[1])
            else
                return 0
            end
            """;

    /** 令牌桶（WP1 条目 29）：按时间连续补充令牌，原子执行避免并发超发。 */
    private static final String TOKEN_BUCKET_LUA = """
            local key = KEYS[1]
            local rate = tonumber(ARGV[1])
            local burst = tonumber(ARGV[2])
            local now = tonumber(ARGV[3])
            local ttl = tonumber(ARGV[4])
            local data = redis.call('hmget', key, 'tokens', 'ts')
            local tokens = tonumber(data[1])
            local ts = tonumber(data[2])
            if tokens == nil or ts == nil then
                tokens = burst
                ts = now
            end
            local delta = math.max(0, now - ts)
            tokens = math.min(burst, tokens + delta * rate)
            local allowed = 0
            if tokens >= 1 then
                tokens = tokens - 1
                allowed = 1
            end
            redis.call('hset', key, 'tokens', tokens, 'ts', now)
            redis.call('expire', key, ttl)
            return allowed
            """;

    /** 续租锁（compare-and-expire）：token 匹配才刷新 TTL。 */
    private static final String RENEW_LOCK_LUA = """
            if redis.call('get', KEYS[1]) == ARGV[1] then
                return redis.call('expire', KEYS[1], ARGV[2])
            else
                return 0
            end
            """;

    /** SSE 每用户订阅配额（v3 §7.2）：清过期、限上限、加入 token 原子执行。 */
    private static final String SSE_ACQUIRE_LUA = """
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', ARGV[1])
            if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[2]) then
                return 0
            end
            redis.call('ZADD', KEYS[1], ARGV[3], ARGV[4])
            redis.call('EXPIRE', KEYS[1], ARGV[5])
            return 1
            """;

    /** 抢锁重试间隔毫秒（对齐 Python _LOCK_RETRY_INTERVAL_SECONDS=0.05）。 */
    private static final long LOCK_RETRY_MILLIS = 50;

    private final RedisClient client;
    private final StatefulRedisConnection<String, String> commands;
    private final RedisCommands<String, String> sync;
    private final String prefix;
    private final long commandTimeoutMillis;
    /**
     * Pub/Sub 订阅连接上限（REDIS_POOL_MAX_CONNECTIONS 的 Java 语义映射）：
     * 每个订阅独占一条连接（审查 F-08——共享连接实现里单个订阅 close 会
     * 杀掉整条连接、其余订阅静默失联），信号量限界防订阅数失控。
     */
    private final Semaphore subscriptionPermits;
    /** {@code MULTI/EXEC} 事务窗口的连接独占锁（见 {@link #incrByFloatWithTtl}）。 */
    private final Object txLock = new Object();
    private volatile boolean closed;

    LettuceRedisService(RedisClient client, StatefulRedisConnection<String, String> commands,
                        Settings.RedisSettings settings) {
        this.client = client;
        this.commands = commands;
        this.sync = commands.sync();
        this.prefix = settings.keyPrefix;
        this.commandTimeoutMillis = Math.round(settings.socketTimeoutSeconds * 1000);
        this.subscriptionPermits = new Semaphore(settings.poolMaxConnections);
    }

    // ── 键 ─────────────────────────────────────────────────────────

    private String k(String key) {
        return prefix + key;
    }

    private <T> T timed(String cmd, java.util.function.Supplier<T> action) {
        long started = System.nanoTime();
        try {
            T result = action.get();
            io.github.paopaonb666.agentbase.extensions.Metrics.redis().observe(cmd,
                    (System.nanoTime() - started) / 1_000_000_000.0, true);
            return result;
        } catch (RuntimeException e) {
            io.github.paopaonb666.agentbase.extensions.Metrics.redis().observe(cmd,
                    (System.nanoTime() - started) / 1_000_000_000.0, false);
            throw e;
        }
    }

    private List<String> k(List<String> keys) {
        List<String> out = new ArrayList<>(keys.size());
        for (String key : keys) {
            out.add(prefix + key);
        }
        return out;
    }

    // ── 字符串原语 ──────────────────────────────────────────────────

    @Override
    public void ping() {
        timed("ping", () -> { sync.ping(); return null; });
    }

    /** 测试观察面：TTL 读数（秒；键缺席 -2 / 无 TTL -1）——集成锁用，包内可见。 */
    long ttlForTest(String key) {
        Long ttl = sync.ttl(k(key));
        return ttl == null ? -2 : ttl;
    }

    @Override
    public String get(String key) {
        return timed("get", () -> sync.get(k(key)));
    }

    @Override
    public void setEx(String key, String value, long ttlSeconds) {
        timed("set_ex", () -> { sync.setex(k(key), ttlSeconds, value); return null; });
    }

    @Override
    public boolean setNx(String key, String value, long ttlSeconds) {
        String ok = timed("set_nx", () -> sync.set(k(key), value, SetArgs.Builder.nx().ex(ttlSeconds)));
        return "OK".equals(ok);
    }

    @Override
    public long delete(String... keys) {
        if (keys.length == 0) {
            return 0;
        }
        List<String> prefixed = new ArrayList<>(keys.length);
        for (String key : keys) {
            prefixed.add(prefix + key);
        }
        Long n = timed("delete", () -> sync.del(prefixed.toArray(new String[0])));
        return n == null ? 0 : n;
    }

    @Override
    public long deletePrefix(String prefixKey) {
        // glob 元字符转义（审查 F-11）：prefixKey 来自调用方拼接的逻辑键料，
        // 含 * ? [ ] 时 SCAN MATCH 会按 glob 语义扩大删除范围——转义后只按
        // 字面前缀匹配（与 FakeRedisService 的 startsWith 语义对齐）。
        String pattern = prefix + escapeGlob(prefixKey) + "*";
        List<String> matched = new ArrayList<>();
        ScanIterator<String> it = ScanIterator.scan(sync, ScanArgs.Builder.matches(pattern).limit(100));
        while (it.hasNext()) {
            matched.add(it.next());
            if (matched.size() >= 500) {
                sync.del(matched.toArray(new String[0]));
                matched.clear();
            }
        }
        if (matched.isEmpty()) {
            return 0;
        }
        Long n = timed("delete_prefix", () -> sync.del(matched.toArray(new String[0])));
        return n == null ? 0 : n;
    }

    /** SCAN MATCH 的 glob 元字符转义：{@code \ * ? [ ]} 逐字符前置反斜杠。 */
    private static String escapeGlob(String prefixKey) {
        StringBuilder sb = new StringBuilder(prefixKey.length());
        for (int i = 0; i < prefixKey.length(); i++) {
            char c = prefixKey.charAt(i);
            if (c == '*' || c == '?' || c == '[' || c == ']' || c == '\\') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    @Override
    public double incrByFloat(String key, double amount) {
        Double value = timed("incr_by_float", () -> sync.incrbyfloat(k(key), amount));
        return value == null ? 0.0 : value;
    }

    @Override
    public void expire(String key, long ttlSeconds) {
        timed("expire", () -> { sync.expire(k(key), ttlSeconds); return null; });
    }

    @Override
    public void incrByFloatWithTtl(String key, double amount, long ttlSeconds) {
        // 事务合并投递（审查 F-09）：INCRBYFLOAT+EXPIRE 在 MULTI/EXEC 内原子
        // 执行——计数路径崩溃窗口不会留下「累加了但无 TTL」的永生键。此前的
        // setAutoFlushCommands(false→flush→true) 实现是连接级状态翻转：并发
        // 调用方交错会把半截命令提前投递（永生键窗口重开）、并让其他线程的
        // 同步命令在 autoFlush=false 窗口内排队悬挂。txLock 保证事务独占共享
        // 连接的整个窗口（MULTI 是连接级状态——不加锁其他线程的命令会被吞进
        // 本事务）；autoFlush 恒为 true，锁外命令不受影响。
        synchronized (txLock) {
            sync.multi();
            try {
                sync.incrbyfloat(k(key), amount);
                sync.expire(k(key), ttlSeconds);
            } finally {
                // 即使队内命令抛错也要退出 MULTI 态（连接级状态残留会让后续
                // 命令全部入队不执行）；连接已死时 exec 失败由 Lettuce 重连态
                // 兜底，AUTO 后新连接不继承 MULTI。
                sync.exec();
            }
        }
    }

    // ── Pub/Sub ─────────────────────────────────────────────────────

    @Override
    public long publish(String channel, String message) {
        Long n = timed("publish", () -> sync.publish(k(channel), message));
        return n == null ? 0 : n;
    }

    @Override
    public PubSubSubscription subscribe(String channel) {
        if (!subscriptionPermits.tryAcquire()) {
            throw new RedisService.SubscriptionLimitException(
                    "Redis 订阅连接已达上限（REDIS_POOL_MAX_CONNECTIONS="
                            + subscriptionPermits.availablePermits() + " 个可用），请稍后重试");
        }
        StatefulRedisPubSubConnection<String, String> conn;
        try {
            // 每订阅独占一条连接（审查 F-08）：Lettuce 的 Pub/Sub 连接进入
            // 订阅态后不能再跑常规命令；此前多条订阅共用一条连接，而单个
            // 订阅的 close 会 conn.close() 整条连接——其余订阅静默失联
            // （队列不再收消息、无错误信号）。
            conn = client.connectPubSub();
            conn.sync().subscribe(k(channel));
        } catch (RuntimeException e) {
            subscriptionPermits.release();
            throw e;
        }
        return new LettucePubSubSubscription(conn, k(channel));
    }

    // ── 分布式锁 ────────────────────────────────────────────────────

    @Override
    public String acquireLock(String key, long ttlSeconds, double acquireTimeoutSeconds) {
        String token = randomToken();
        long deadline = System.nanoTime() + (long) (acquireTimeoutSeconds * 1_000_000_000L);
        while (true) {
            if (setNx(key, token, ttlSeconds)) {
                return token;
            }
            if (System.nanoTime() >= deadline) {
                return null;
            }
            try {
                Thread.sleep(LOCK_RETRY_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    @Override
    public boolean renewLock(String key, String token, long ttlSeconds) {
        Long result = timed("renew_lock", () -> sync.eval(RENEW_LOCK_LUA, ScriptOutputType.INTEGER,
                new String[]{k(key)}, token, String.valueOf(ttlSeconds)));
        return result != null && result == 1;
    }

    @Override
    public boolean releaseLock(String key, String token) {
        Long result = timed("release_lock", () -> sync.eval(RELEASE_LOCK_LUA, ScriptOutputType.INTEGER,
                new String[]{k(key)}, token));
        return result != null && result == 1;
    }

    @Override
    public boolean rateLimitAllow(String key, double ratePerSecond, int burst,
                                  double nowSeconds, long ttlSeconds) {
        Long result = timed("rate_limit", () -> sync.eval(TOKEN_BUCKET_LUA, ScriptOutputType.INTEGER,
                new String[]{k(key)}, String.valueOf(ratePerSecond), String.valueOf(burst),
                String.valueOf(nowSeconds), String.valueOf(ttlSeconds)));
        return result != null && result == 1;
    }

    @Override
    public String xadd(String key, java.util.Map<String, String> fields, int maxLen,
                       long expireSeconds) {
        return timed("xadd", () -> {
            // Lettuce 签名为 xadd(key, XAddArgs, body)：顺序写反会落到
            // xadd(K, Object...) 变参重载，Netty 编码期抛 EncoderException。
            XAddArgs args = XAddArgs.Builder.maxlen(Math.max(1, maxLen)).approximateTrimming();
            String id = sync.xadd(k(key), args, fields);
            sync.expire(k(key), Math.max(1, expireSeconds));
            return id;
        });
    }

    @Override
    public java.util.List<StreamEntry> xread(String key, String afterId, int count,
                                             long blockMillis) {
        return timed("xread", () -> {
            java.util.List<StreamMessage<String, String>> messages = sync.xread(
                    XReadArgs.Builder.count(Math.max(1, count)).block(Math.max(0, blockMillis)),
                    XReadArgs.StreamOffset.from(k(key), afterId == null ? "0-0" : afterId));
            java.util.List<StreamEntry> out = new java.util.ArrayList<>();
            if (messages != null) {
                for (StreamMessage<String, String> message : messages) {
                    out.add(new StreamEntry(message.getId(),
                            new java.util.LinkedHashMap<>(message.getBody())));
                }
            }
            return out;
        });
    }

    @Override
    public boolean sseAcquire(String key, String token, long nowMillis,
                              long expiresAtMillis, int maxPerUser, long keyTtlSeconds) {
        Long result = timed("sse_acquire", () -> sync.eval(SSE_ACQUIRE_LUA,
                ScriptOutputType.INTEGER, new String[]{k(key)},
                String.valueOf(nowMillis), String.valueOf(maxPerUser),
                String.valueOf(expiresAtMillis), token, String.valueOf(keyTtlSeconds)));
        return result != null && result == 1;
    }

    @Override
    public void sseRefresh(String key, String token, long expiresAtMillis, long keyTtlSeconds) {
        timed("sse_refresh", () -> {
            sync.zadd(k(key), expiresAtMillis, token);
            sync.expire(k(key), Math.max(1, keyTtlSeconds));
            return null;
        });
    }

    @Override
    public void sseRelease(String key, String token) {
        timed("sse_release", () -> sync.zrem(k(key), token));
    }

    @Override
    public RedisPipeline pipeline() {
        return new LettucePipeline();
    }

    /** 管道实现：连接级 autoFlush 关闭窗口内入队，一次 flush 后收集结果。 */
    private final class LettucePipeline implements RedisPipeline {
        private final List<java.util.function.Supplier<io.lettuce.core.RedisFuture<?>>> ops =
                new ArrayList<>();

        @Override
        public RedisPipeline get(String key) {
            ops.add(() -> commands.async().get(k(key)));
            return this;
        }

        @Override
        public RedisPipeline setEx(String key, String value, long ttlSeconds) {
            ops.add(() -> commands.async().setex(k(key), ttlSeconds, value));
            return this;
        }

        @Override
        public RedisPipeline setNx(String key, String value, long ttlSeconds) {
            ops.add(() -> commands.async().set(k(key), value, SetArgs.Builder.nx().ex(ttlSeconds)));
            return this;
        }

        @Override
        public RedisPipeline delete(String... keys) {
            if (keys != null && keys.length > 0) {
                List<String> prefixed = k(List.of(keys));
                ops.add(() -> commands.async().del(prefixed.toArray(new String[0])));
            }
            return this;
        }

        @Override
        public java.util.List<Object> execute() {
            long started = System.nanoTime();
            try {
                synchronized (txLock) {
                    commands.setAutoFlushCommands(false);
                    List<io.lettuce.core.RedisFuture<?>> futures = new ArrayList<>(ops.size());
                    try {
                        for (var op : ops) {
                            futures.add(op.get());
                        }
                    } finally {
                        commands.flushCommands();
                        commands.setAutoFlushCommands(true);
                    }
                    List<Object> results = new ArrayList<>(futures.size());
                    for (var future : futures) {
                        results.add(future.get());
                    }
                    io.github.paopaonb666.agentbase.extensions.Metrics.redis().observe("pipeline",
                            (System.nanoTime() - started) / 1_000_000_000.0, true);
                    return results;
                }
            } catch (RuntimeException e) {
                io.github.paopaonb666.agentbase.extensions.Metrics.redis().observe("pipeline",
                        (System.nanoTime() - started) / 1_000_000_000.0, false);
                throw e;
            } catch (Exception e) {
                io.github.paopaonb666.agentbase.extensions.Metrics.redis().observe("pipeline",
                        (System.nanoTime() - started) / 1_000_000_000.0, false);
                throw new RedisService.RedisServiceError("redis pipeline failed", e);
            }
        }
    }

    // ── 生命周期 ────────────────────────────────────────────────────

    /** 锁持有者 token（对齐 Python secrets.token_hex(16)）。 */
    private static String randomToken() {
        byte[] raw = new byte[16];
        new SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : raw) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16))
                    .append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        // 订阅连接归各订阅者自有（审查 F-08 改造后无共享连接可关）——服务级
        // close 只回收命令连接与客户端；存活订阅的连接随其 close 或进程退出释放。
        try {
            commands.close();
        } catch (RuntimeException ignored) {
            // 关闭路径不抛：底层 socket 可能已死。
        }
        client.shutdown();
    }

    /**
     * 单条订阅的拉取句柄：每订阅独占一条 Pub/Sub 连接（审查 F-08），Lettuce
     * Pub/Sub 是推送模型，这里经有界队列转成 Python {@code get_message(timeout)}
     * 的轮询语义——{@code nextMessage} 阻塞带超时，外层随时可放弃；队列满时
     * 丢最旧（镜像消费是 best-effort 观测面，丢事件优于撑爆内存，对齐 SSE
     * 镜像 at-most-once 契约）。close 退订并释放<b>自己的</b>连接与许可——
     * 不影响其他订阅。
     */
    private final class LettucePubSubSubscription implements PubSubSubscription {
        private static final int QUEUE_CAPACITY = 512;

        private final StatefulRedisPubSubConnection<String, String> conn;
        private final String channel;
        private final LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>(QUEUE_CAPACITY);
        private final AtomicBoolean closed = new AtomicBoolean(false);

        LettucePubSubSubscription(StatefulRedisPubSubConnection<String, String> conn, String channel) {
            this.conn = conn;
            this.channel = channel;
            conn.addListener(new RedisPubSubAdapter<>() {
                @Override
                public void message(String ch, String message) {
                    if (channel.equals(ch) && !queue.offer(message)) {
                        queue.poll(); // 满则丢最旧，给新消息让位
                        queue.offer(message);
                    }
                }
            });
        }

        @Override
        public String nextMessage(long timeoutSeconds) {
            if (closed.get()) {
                return null;
            }
            try {
                return queue.poll(timeoutSeconds, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            try {
                conn.sync().unsubscribe(channel);
            } catch (RuntimeException ignored) {
                // 连接可能已死。
            }
            try {
                conn.close();
            } catch (RuntimeException ignored) {
                // 同上。
            }
            subscriptionPermits.release();
        }
    }
}
