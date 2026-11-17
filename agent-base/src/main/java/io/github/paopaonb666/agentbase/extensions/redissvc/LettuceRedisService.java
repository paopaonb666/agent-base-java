package io.github.paopaonb666.agentbase.extensions.redissvc;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import io.lettuce.core.RedisClient;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanIterator;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.SetArgs;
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

    /** 抢锁重试间隔毫秒（对齐 Python _LOCK_RETRY_INTERVAL_SECONDS=0.05）。 */
    private static final long LOCK_RETRY_MILLIS = 50;

    private final RedisClient client;
    private final StatefulRedisConnection<String, String> commands;
    private final RedisCommands<String, String> sync;
    private final String prefix;
    private final long commandTimeoutMillis;
    private volatile StatefulRedisPubSubConnection<String, String> pubsubConnection;
    private volatile boolean closed;

    LettuceRedisService(RedisClient client, StatefulRedisConnection<String, String> commands,
                        Settings.RedisSettings settings) {
        this.client = client;
        this.commands = commands;
        this.sync = commands.sync();
        this.prefix = settings.keyPrefix;
        this.commandTimeoutMillis = Math.round(settings.socketTimeoutSeconds * 1000);
    }

    // ── 键 ─────────────────────────────────────────────────────────

    private String k(String key) {
        return prefix + key;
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
        sync.ping();
    }

    @Override
    public String get(String key) {
        return sync.get(k(key));
    }

    @Override
    public void setEx(String key, String value, long ttlSeconds) {
        sync.setex(k(key), ttlSeconds, value);
    }

    @Override
    public boolean setNx(String key, String value, long ttlSeconds) {
        String ok = sync.set(k(key), value, SetArgs.Builder.nx().ex(ttlSeconds));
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
        Long n = sync.del(prefixed.toArray(new String[0]));
        return n == null ? 0 : n;
    }

    @Override
    public long deletePrefix(String prefixKey) {
        String pattern = prefix + prefixKey + "*";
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
        Long n = sync.del(matched.toArray(new String[0]));
        return n == null ? 0 : n;
    }

    @Override
    public double incrByFloat(String key, double amount) {
        Double value = sync.incrbyfloat(k(key), amount);
        return value == null ? 0.0 : value;
    }

    @Override
    public void expire(String key, long ttlSeconds) {
        sync.expire(k(key), ttlSeconds);
    }

    @Override
    public void incrByFloatWithTtl(String key, double amount, long ttlSeconds) {
        // 合并投递：关自动 flush → 两条命令排队 → 一次 flushCommands 发送
        // （单 write，服务端按序执行——原子性由「一次网络投递」保证到
        // 崩溃窗口无中间态的程度）。
        commands.setAutoFlushCommands(false);
        try {
            sync.incrbyfloat(k(key), amount);
            sync.expire(k(key), ttlSeconds);
            commands.flushCommands();
        } finally {
            commands.setAutoFlushCommands(true);
        }
    }

    // ── Pub/Sub ─────────────────────────────────────────────────────

    @Override
    public long publish(String channel, String message) {
        Long n = sync.publish(k(channel), message);
        return n == null ? 0 : n;
    }

    @Override
    public PubSubSubscription subscribe(String channel) {
        StatefulRedisPubSubConnection<String, String> conn = pubsubConnection();
        conn.sync().subscribe(k(channel));
        return new LettucePubSubSubscription(conn, k(channel));
    }

    /**
     * Pub/Sub 共享连接惰性建立：Lettuce 的 Pub/Sub 连接进入订阅态后不能
     * 再跑常规命令，但多条订阅可共用一条连接（Redis 协议按订阅归属分发）。
     */
    private StatefulRedisPubSubConnection<String, String> pubsubConnection() {
        StatefulRedisPubSubConnection<String, String> conn = pubsubConnection;
        if (conn == null) {
            synchronized (this) {
                if (pubsubConnection == null) {
                    pubsubConnection = client.connectPubSub();
                }
                conn = pubsubConnection;
            }
        }
        return conn;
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
    public boolean releaseLock(String key, String token) {
        Long result = sync.eval(RELEASE_LOCK_LUA, ScriptOutputType.INTEGER,
                new String[]{k(key)}, token);
        return result != null && result == 1;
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
        StatefulRedisPubSubConnection<String, String> conn = pubsubConnection;
        if (conn != null) {
            try {
                conn.close();
            } catch (RuntimeException ignored) {
                // 关闭路径不抛：底层 socket 可能已死。
            }
        }
        try {
            commands.close();
        } catch (RuntimeException ignored) {
            // 同上。
        }
        client.shutdown();
    }

    /**
     * 单条订阅的拉取句柄：Lettuce Pub/Sub 是推送模型，这里经有界队列转成
     * Python {@code get_message(timeout)} 的轮询语义——{@code nextMessage}
     * 阻塞带超时，外层随时可放弃；队列满时丢最旧（镜像消费是 best-effort
     * 观测面，丢事件优于撑爆内存，对齐 SSE 镜像 at-most-once 契约）。
     */
    private static final class LettucePubSubSubscription implements PubSubSubscription {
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
        }
    }
}
