package io.github.paopaonb666.agentbase.core.redis;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.SetArgs;
import io.lettuce.core.api.StatefulRedisConnection;

import io.github.paopaonb666.agentbase.core.storage.tree.TreeLockPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Redis 共享状态服务（ADR-012，Java 对等移植）：连接生命周期 + 带键前缀的
 * 原语面。Redis 在基座里承载的是<b>治理状态外置</b>（成本/预算计数、nonce
 * 防重放、分布式锁、SSE 事件镜像），不是对话或记忆的持久化后端——
 * {@code REDIS_ENABLED=false} 时本类不会被装配，上述能力全部回退进程内实现
 * （单进程口径）。
 *
 * <p>设计说明（移植 redissvc.py 注释，差异项见 java/README 差异账本）：
 * <ul>
 *   <li><b>依赖收敛</b>：各消费方只依赖 {@code RedisService} 原语面与
 *       {@link TreeLockPort}，不触碰 Lettuce 客户端——测试用手写 fake 替换；
 *   <li><b>键前缀</b>：所有键与频道自动拼接 {@code REDIS_KEY_PREFIX}
 *       （默认 {@code agent_base:}），同一实例上多应用共享互不踩踏；
 *   <li><b>命令超时</b>：{@code REDIS_SOCKET_TIMEOUT_SECONDS} 作用于全部
 *       命令——治理路径（预算门 / nonce 校验）绝不因 Redis 慢而拖垮请求；
 *   <li><b>连接模型（与 Python 的差异）</b>：Lettuce 的共享连接线程安全且
 *       命令多路复用——同步原语（GET/SET/INCRBYFLOAT/EVAL/PUBLISH）走单
 *       连接，无需连接池；{@code REDIS_POOL_MAX_CONNECTIONS} 语义映射为
 *       Pub/Sub 订阅连接上限（每个订阅者独占一条连接，信号量限界）；
 *   <li><b>启用即承诺</b>：{@code create} 握手（ping）失败即抛
 *       {@link RedisServiceError}（启动 fail-fast），绝不静默降级成"假共享"。
 *   </li>
 * </ul>
 */
public final class RedisService implements TreeLockPort, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(RedisService.class);

    /** 抢锁重试间隔：足够细以快速拿到刚释放的锁，又不打满 Redis。 */
    private static final long LOCK_RETRY_MILLIS = 50;

    /** 安全释放锁（compare-and-delete）：只有 token 匹配（锁仍归本持有者）才
     * 删除——防止删掉 TTL 过期后他人已抢到的锁。 */
    private static final String RELEASE_LOCK_LUA = """
            if redis.call('get', KEYS[1]) == ARGV[1] then
                return redis.call('del', KEYS[1])
            else
                return 0
            end""";

    private static final SecureRandom RANDOM = new SecureRandom();

    /** 握手失败（启用即承诺的 fail-fast）。 */
    public static final class RedisServiceError extends RuntimeException {
        public RedisServiceError(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final RedisClient client;
    private final StatefulRedisConnection<String, String> shared;
    private final String prefix;
    private final double commandTimeoutSeconds;
    /** Pub/Sub 订阅连接上限（REDIS_POOL_MAX_CONNECTIONS 的 Java 语义映射）。 */
    private final Semaphore subscriptionPermits;
    private final AtomicInteger activeSubscriptions = new AtomicInteger();

    private RedisService(RedisClient client, StatefulRedisConnection<String, String> shared,
                         String prefix, double commandTimeoutSeconds, int subscriptionLimit) {
        this.client = client;
        this.shared = shared;
        this.prefix = prefix;
        this.commandTimeoutSeconds = commandTimeoutSeconds;
        this.subscriptionPermits = new Semaphore(subscriptionLimit);
    }

    /**
     * 建立连接并握手（ping）；不可达时抛 {@link RedisServiceError}
     * （启动 fail-fast，绝不静默降级——"假共享"比不可用更危险）。
     */
    public static RedisService create(io.github.paopaonb666.agentbase.core.config.Settings settings) {
        var cfg = settings.redis;
        RedisURI uri = RedisURI.create(cfg.url);
        String password = cfg.password.value().strip();
        if (!password.isEmpty()) {
            // REDIS_PASSWORD 优先于 URL 内嵌密码。
            uri.setPassword(password.toCharArray());
        }
        RedisClient client = RedisClient.create(uri);
        try {
            StatefulRedisConnection<String, String> shared = client.connect();
            shared.setTimeout(Duration.ofMillis((long) (cfg.socketTimeoutSeconds * 1000)));
            try {
                shared.sync().ping();
            } catch (Exception exc) {
                shared.close();
                throw exc;
            }
            return new RedisService(client, shared, cfg.keyPrefix, cfg.socketTimeoutSeconds,
                    cfg.poolMaxConnections);
        } catch (Exception exc) {
            client.shutdown();
            throw new RedisServiceError(
                    "REDIS_ENABLED=true but Redis is unreachable at '%s' (%s: %s); set REDIS_ENABLED=false "
                            + "for single-process deployments or fix the connection"
                            .formatted(cfg.url, exc.getClass().getSimpleName(), exc.getMessage()),
                    exc);
        }
    }

    // ── 生命周期 ─────────────────────────────────────────────────────

    /** 握手探活（/health 与装配复用）；失败抛出由调用方映射。 */
    public void ping() {
        shared.sync().ping();
    }

    /** 释放连接与客户端。 */
    @Override
    public void close() {
        shared.close();
        client.shutdown();
    }

    /** /health 组件读数：探活成功 ok，失败返回异常摘要（调用方转 degraded）。 */
    public String healthProbe() {
        try {
            ping();
            return "ok";
        } catch (Exception e) {
            return "error:" + e.getClass().getSimpleName();
        }
    }

    // ── 键前缀 ───────────────────────────────────────────────────────

    /** 逻辑键名 → 物理键名（前缀拼接；消费方只使用逻辑键）。 */
    public String key(String key) {
        return prefix + key;
    }

    private <T> T sync(java.util.function.Function<StatefulRedisConnection<String, String>, T> body) {
        shared.setTimeout(Duration.ofMillis((long) (commandTimeoutSeconds * 1000)));
        return body.apply(shared);
    }

    // ── 字符串原语 ───────────────────────────────────────────────────

    /** 读取字符串值；缺席返回 null。 */
    public String get(String key) {
        return sync(conn -> conn.sync().get(key(key)));
    }

    /** 写入带 TTL 的字符串值。 */
    public void setEx(String key, String value, int ttlSeconds) {
        sync(conn -> conn.sync().setex(key(key), ttlSeconds, value));
    }

    /** {@code SET key value NX EX ttl}：键不存在才写入（nonce/抢锁语义）。 */
    public boolean setNx(String key, String value, int ttlSeconds) {
        String result = sync(conn -> conn.sync().set(key(key), value,
                SetArgs.Builder.nx().ex(ttlSeconds)));
        return "OK".equals(result);
    }

    /** 删除若干键，返回删除数量。 */
    public long delete(String... keys) {
        if (keys.length == 0) {
            return 0;
        }
        String[] physical = new String[keys.length];
        for (int i = 0; i < keys.length; i++) {
            physical[i] = key(keys[i]);
        }
        return sync(conn -> conn.sync().del(physical));
    }

    /** 浮点原子累加（成本计数器），返回累加后的值。 */
    public double incrByFloat(String key, double amount) {
        return sync(conn -> conn.sync().incrbyfloat(key(key), amount));
    }

    /** 刷新键 TTL。 */
    public void expire(String key, int ttlSeconds) {
        sync(conn -> conn.sync().expire(key(key), ttlSeconds));
    }

    // ── Pub/Sub（SSE 事件镜像） ─────────────────────────────────────

    /** 发布消息到频道（返回接收到的订阅者数）；频道同样拼接前缀。 */
    public long publish(String channel, String message) {
        return sync(conn -> conn.sync().publish(key(channel), message));
    }

    /** 当前活跃订阅数（观测面）。 */
    public int activeSubscriptions() {
        return activeSubscriptions.get();
    }

    /**
     * 订阅频道的监听器句柄：每个订阅独占一条连接（Pub/Sub 协议约束），
     * {@code REDIS_POOL_MAX_CONNECTIONS} 以信号量限界——满额时抛
     * {@link SubscriptionLimitException}（观察端点映射 429，让客户端按
     * SSE 惯例退避重连）。消费者关闭时 {@link Subscription#close()} 退订。
     */
    public Subscription subscribe(String channel, java.util.function.Consumer<String> listener) {
        if (!subscriptionPermits.tryAcquire()) {
            throw new SubscriptionLimitException(
                    "SSE 订阅数已达上限（REDIS_POOL_MAX_CONNECTIONS=" + subscriptionPermits
                            .availablePermits() + "+" + activeSubscriptions.get() + "），请稍后重试");
        }
        io.lettuce.core.pubsub.StatefulRedisPubSubConnection<String, String> connection =
                client.connectPubSub();
        try {
            connection.addListener(new io.lettuce.core.pubsub.RedisPubSubAdapter<>() {
                @Override
                public void message(String channel, String message) {
                    listener.accept(message);
                }
            });
            connection.sync().subscribe(key(channel));
        } catch (RuntimeException e) {
            connection.close();
            subscriptionPermits.release();
            throw e;
        }
        activeSubscriptions.incrementAndGet();
        return new Subscription(connection);
    }

    /** 订阅数超限（观察端点映射 429）。 */
    public static final class SubscriptionLimitException extends RuntimeException {
        public SubscriptionLimitException(String message) {
            super(message);
        }
    }

    /** 一个活跃的 Pub/Sub 订阅（观察端点用）。 */
    public final class Subscription implements AutoCloseable {
        private final io.lettuce.core.pubsub.StatefulRedisPubSubConnection<String, String> connection;
        private boolean closed;

        private Subscription(io.lettuce.core.pubsub.StatefulRedisPubSubConnection<String, String> connection) {
            this.connection = connection;
        }

        @Override
        public void close() {
            synchronized (this) {
                if (closed) {
                    return;
                }
                closed = true;
            }
            connection.close();
            activeSubscriptions.decrementAndGet();
            subscriptionPermits.release();
        }
    }

    // ── 分布式锁（TreeLockPort 实现） ───────────────────────────────

    /**
     * {@code SET NX PX} + 持有者 token；超时未抢到返回 null（由调用方决定
     * 跳过还是放弃）。TTL 兜底持有者崩溃后的死锁。阻塞重试：调用方是
     * servlet 线程 / 后台任务线程，线程内 sleep 不占额外资源。
     */
    @Override
    public String acquireLock(String key, int ttlSeconds, double acquireTimeoutSeconds) {
        String token = newToken();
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

    /** 释放锁（compare-and-delete）；token 不匹配（锁已易主）不删除。 */
    @Override
    public boolean releaseLock(String key, String token) {
        Long result = sync(conn -> conn.sync().eval(
                RELEASE_LOCK_LUA, ScriptOutputType.INTEGER, new String[]{key(key)}, token));
        return result != null && result > 0;
    }

    private static String newToken() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
