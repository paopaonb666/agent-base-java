package io.github.paopaonb666.agentbase.core.graph;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import io.github.paopaonb666.agentbase.core.RedisKeys;
import io.github.paopaonb666.agentbase.extensions.redissvc.FakeRedisService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** RunLocks：本地回退 + Redis 分布式锁 + 续租 + 故障回退。 */
class RunLocksTest {

    @AfterEach
    void cleanup() {
        RunLocks.clearLocalForTest();
    }

    @Test
    void localLockIsMutuallyExclusiveAndReleasable() throws Exception {
        RunLocks.Handle first = RunLocks.tryAcquire("chat:local-1", null);
        assertNotNull(first);
        assertFalse(first.distributed());
        assertTrue(RunLocks.isBusy("chat:local-1", null));
        java.util.concurrent.atomic.AtomicReference<RunLocks.Handle> other =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread contender = new Thread(() -> other.set(RunLocks.tryAcquire("chat:local-1", null)));
        contender.start();
        contender.join(2_000);
        assertNull(other.get(), "其他线程抢锁应失败");
        assertNotNull(RunLocks.tryAcquire("chat:local-2", null), "不同线程互不影响");
        first.release();
        first.release(); // 幂等
        assertFalse(RunLocks.isBusy("chat:local-1", null));
        RunLocks.Handle again = RunLocks.tryAcquire("chat:local-1", null);
        assertNotNull(again);
        again.release();
    }

    @Test
    void redisLockUsesTokenAndReleasesKey() {
        FakeRedisService redis = new FakeRedisService();
        RunLocks.Handle handle = RunLocks.tryAcquire("chat:redis-1", redis);
        assertNotNull(handle);
        assertTrue(handle.distributed());
        assertEquals("chat:redis-1", handle.threadId());
        assertNotNull(redis.get(RedisKeys.runLock("chat:redis-1")));
        assertTrue(RunLocks.isBusy("chat:redis-1", redis));
        assertNull(RunLocks.tryAcquire("chat:redis-1", redis), "分布式锁被占用时返回 null");
        handle.release();
        assertNull(redis.get(RedisKeys.runLock("chat:redis-1")));
        assertFalse(RunLocks.isBusy("chat:redis-1", redis));
    }

    @Test
    void redisFailureFallsBackToLocalLock() throws Exception {
        FakeRedisService broken = new FakeRedisService() {
            @Override
            public String acquireLock(String key, long ttlSeconds, double acquireTimeoutSeconds) {
                throw new IllegalStateException("redis down");
            }

            @Override
            public String get(String key) {
                throw new IllegalStateException("redis down");
            }
        };
        RunLocks.Handle handle = RunLocks.tryAcquire("chat:fallback-1", broken);
        assertNotNull(handle);
        assertFalse(handle.distributed());
        assertTrue(RunLocks.isBusy("chat:fallback-1", broken), "Redis 探针失败按本地锁口径");
        java.util.concurrent.atomic.AtomicReference<RunLocks.Handle> other =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread contender = new Thread(() -> other.set(RunLocks.tryAcquire("chat:fallback-1", broken)));
        contender.start();
        contender.join(2_000);
        assertNull(other.get(), "回退本地锁同样互斥");
        handle.release();
        assertFalse(RunLocks.isBusy("chat:fallback-1", broken));
    }

    @Test
    void renewalKeepsDistributedLockAlive() throws Exception {
        AtomicInteger renewals = new AtomicInteger();
        FakeRedisService redis = new FakeRedisService() {
            @Override
            public boolean renewLock(String key, String token, long ttlSeconds) {
                renewals.incrementAndGet();
                return super.renewLock(key, token, ttlSeconds);
            }
        };
        RunLocks.Handle handle = RunLocks.tryAcquire("chat:renew-1", redis, 60, 20);
        assertNotNull(handle);
        long deadline = System.currentTimeMillis() + 2_000;
        while (renewals.get() == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(renewals.get() > 0, "后台续租应至少执行一次");
        handle.release();
        int afterRelease = renewals.get();
        Thread.sleep(80);
        assertEquals(afterRelease, renewals.get(), "释放后停止续租");
    }

    @Test
    void renewalStopsWhenLockLost() throws Exception {
        AtomicInteger renewals = new AtomicInteger();
        FakeRedisService redis = new FakeRedisService() {
            @Override
            public boolean renewLock(String key, String token, long ttlSeconds) {
                renewals.incrementAndGet();
                return false;
            }
        };
        RunLocks.Handle handle = RunLocks.tryAcquire("chat:lost-1", redis, 60, 20);
        assertNotNull(handle);
        long deadline = System.currentTimeMillis() + 2_000;
        while (renewals.get() == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(renewals.get() > 0);
        int afterLost = renewals.get();
        Thread.sleep(80);
        assertEquals(afterLost, renewals.get(), "锁已易主后停止续租");
        handle.release();
    }

    @Test
    void renewalToleratesTransientFailure() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        FakeRedisService redis = new FakeRedisService() {
            @Override
            public boolean renewLock(String key, String token, long ttlSeconds) {
                if (attempts.incrementAndGet() == 1) {
                    throw new IllegalStateException("transient");
                }
                return super.renewLock(key, token, ttlSeconds);
            }
        };
        RunLocks.Handle handle = RunLocks.tryAcquire("chat:transient-1", redis, 60, 20);
        assertNotNull(handle);
        long deadline = System.currentTimeMillis() + 2_000;
        while (attempts.get() < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(attempts.get() >= 2, "瞬时异常后下个心跳重试");
        handle.release();
    }
}
