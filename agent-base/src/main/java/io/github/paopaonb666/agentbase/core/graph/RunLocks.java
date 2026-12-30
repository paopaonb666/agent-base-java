package io.github.paopaonb666.agentbase.core.graph;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.paopaonb666.agentbase.core.RedisKeys;
import io.github.paopaonb666.agentbase.extensions.redissvc.RedisService;

/**
 * 同线程运行互斥锁（WP1 条目 27/28）：Redis 分布式锁 + 进程内回退。
 *
 * <p>Redis 在场时使用 {@code lock:run:{thread_id}}（非阻塞 {@code SET NX PX}
 * + token + Lua 安全释放 + 后台续租），多 worker 下同样互斥；Redis 缺席或
 * 故障时回退进程内 {@link ReentrantLock}（单进程语义不变）。调用方只依赖
 * {@link Handle#release()}，断连/异常路径由 finally 覆盖。
 *
 * @deprecated 0.6.0 W1 起新 Run 引擎（inline 与 queue）不再获取 RunLocks：
 *     线程独占由 {@code core.run.RunService} 的 I1（thread_index 行锁 +
 *     occupying 查询）保证，执行期互斥由 DB 租约（lease_owner/lease_epoch）
 *     保证；本类只留在旧子图/旧调用路径（v3 §5.3），W4 旧路由委托完成后退役。
 */
@Deprecated
public final class RunLocks {

    private static final Logger LOG = LoggerFactory.getLogger(RunLocks.class);

    /** 运行锁 TTL（秒）：长流式对话超过 TTL 时由后台任务续租。 */
    public static final long TTL_SECONDS = 60;
    /** 续租间隔（毫秒）：TTL/3。 */
    public static final long RENEW_INTERVAL_MILLIS = TTL_SECONDS * 1000 / 3;

    private static final ConcurrentHashMap<String, ReentrantLock> LOCAL_LOCKS =
            new ConcurrentHashMap<>();
    private static final ScheduledExecutorService RENEWER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "run-lock-renewer");
        t.setDaemon(true);
        return t;
    });

    private RunLocks() {}

    /** 已持有的运行权句柄；release 幂等。 */
    public static final class Handle implements AutoCloseable {
        private final String threadId;
        private final ReentrantLock localLock;
        private final RedisService redis;
        private final String token;
        private final long ttlSeconds;
        private final AtomicBoolean released = new AtomicBoolean(false);
        private volatile ScheduledFuture<?> renewal;

        private Handle(String threadId, ReentrantLock localLock, RedisService redis,
                       String token, long ttlSeconds) {
            this.threadId = threadId;
            this.localLock = localLock;
            this.redis = redis;
            this.token = token;
            this.ttlSeconds = ttlSeconds;
        }

        public boolean distributed() {
            return redis != null && token != null;
        }

        public String threadId() {
            return threadId;
        }

        void startRenewal(long intervalMillis) {
            if (!distributed()) {
                return;
            }
            renewal = RENEWER.scheduleAtFixedRate(this::renewOnce,
                    intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
        }

        private void renewOnce() {
            if (released.get()) {
                return;
            }
            try {
                boolean renewed = redis.renewLock(RedisKeys.runLock(threadId), token, ttlSeconds);
                if (!renewed) {
                    LOG.warn("run lock: 锁已易主，停止续租（thread={}）", threadId);
                    cancelRenewal();
                }
            } catch (RuntimeException e) {
                // 瞬时 Redis 异常不杀续租任务：下个心跳重试；只有锁已易主才停手。
                LOG.warn("run lock: 续租请求失败（下个心跳重试，thread={}）", threadId, e);
            }
        }

        private void cancelRenewal() {
            ScheduledFuture<?> future = renewal;
            if (future != null) {
                future.cancel(false);
                renewal = null;
            }
        }

        public void release() {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            cancelRenewal();
            if (distributed()) {
                try {
                    redis.releaseLock(RedisKeys.runLock(threadId), token);
                } catch (RuntimeException e) {
                    LOG.warn("run lock: 释放失败（TTL 兜底过期，thread={}）", threadId, e);
                }
                return;
            }
            if (localLock != null) {
                localLock.unlock();
                if (!localLock.isLocked() && !localLock.hasQueuedThreads()) {
                    LOCAL_LOCKS.remove(threadId, localLock);
                }
            }
        }

        @Override
        public void close() {
            release();
        }
    }

    /** 非阻塞认领运行权；已被持有返回 null（调用方转 409）。 */
    public static Handle tryAcquire(String threadId, RedisService redis) {
        return tryAcquire(threadId, redis, TTL_SECONDS, RENEW_INTERVAL_MILLIS);
    }

    /** 可注入 TTL/续租间隔的测试形态。 */
    public static Handle tryAcquire(String threadId, RedisService redis,
                                    long ttlSeconds, long renewIntervalMillis) {
        if (redis != null) {
            String key = RedisKeys.runLock(threadId);
            try {
                String token = redis.acquireLock(key, ttlSeconds, 0.0);
                if (token == null) {
                    return null;
                }
                Handle handle = new Handle(threadId, null, redis, token, ttlSeconds);
                handle.startRenewal(Math.max(1, renewIntervalMillis));
                return handle;
            } catch (RuntimeException e) {
                LOG.warn("run lock: Redis 不可用，回退进程内锁（thread={}）", threadId, e);
            }
        }
        ReentrantLock local = LOCAL_LOCKS.computeIfAbsent(threadId, k -> new ReentrantLock());
        if (!local.tryLock()) {
            return null;
        }
        return new Handle(threadId, local, null, null, ttlSeconds);
    }

    /** 探针：该线程当前是否在跑（本地锁或 Redis 键存在）。 */
    public static boolean isBusy(String threadId, RedisService redis) {
        ReentrantLock local = LOCAL_LOCKS.get(threadId);
        if (local != null && local.isLocked()) {
            return true;
        }
        if (redis != null) {
            try {
                return redis.get(RedisKeys.runLock(threadId)) != null;
            } catch (RuntimeException e) {
                LOG.debug("run lock: Redis 探针失败，按本地口径（thread={}）", threadId, e);
            }
        }
        return false;
    }

    /** 测试清理：释放全部本地锁（不触碰 Redis）。 */
    static void clearLocalForTest() {
        LOCAL_LOCKS.clear();
    }
}
