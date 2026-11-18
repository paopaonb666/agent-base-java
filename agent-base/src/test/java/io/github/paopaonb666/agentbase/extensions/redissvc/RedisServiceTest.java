package io.github.paopaonb666.agentbase.extensions.redissvc;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.github.paopaonb666.agentbase.core.config.Settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Redis 服务原语面语义（经 {@link FakeRedisService}——ADR-012 测试惯例：
 * 消费方测试不依赖真实 Redis）。锁互斥 / token 错配不释放 / TTL 兜底 /
 * 前缀隔离 / pub-sub 扇出在这里锁定；真连语义走
 * {@link RedisServiceIntegrationTest}。
 */
class RedisServiceTest {

    @Test
    void keysAndChannelsCarryThePrefix() {
        FakeRedisService fake = new FakeRedisService("app1:");
        fake.setEx("governance:key", "v", 60);
        assertEquals("v", fake.get("governance:key"));
        assertEquals("v", fake.peek("governance:key")); // 原始全键 = 前缀 + 逻辑键
        assertEquals("v", fake.get("governance:key")); // 逻辑键读回一致
        // 前缀隔离：不同前缀的替身互不可见。
        FakeRedisService other = new FakeRedisService("app2:");
        assertNull(other.get("governance:key"));
    }

    @Test
    void setNxOnlyWritesWhenAbsent() {
        FakeRedisService fake = new FakeRedisService();
        assertTrue(fake.setNx("nonce:u1:n1", "1", 60));
        assertFalse(fake.setNx("nonce:u1:n1", "2", 60), "键存在即拒绝（nonce 防重放语义）");
        assertEquals("1", fake.get("nonce:u1:n1"));
    }

    @Test
    void ttlExpiryIsLazilyCollected() {
        FakeRedisService fake = new FakeRedisService();
        fake.setEx("snap:thread", "{}", 3600);
        assertEquals("{}", fake.get("snap:thread"));
        fake.expireImmediately("snap:thread");
        assertNull(fake.get("snap:thread"), "过期后读为 null（惰性回收）");
        // 过期后 setNx 重新可写入（TTL 兜底后的锁再抢语义）。
        assertTrue(fake.setNx("snap:thread", "{}", 3600));
    }

    @Test
    void deleteAndDeletePrefix() {
        FakeRedisService fake = new FakeRedisService();
        fake.setEx("a", "1", 60);
        fake.setEx("b", "2", 60);
        fake.setEx("snap:x", "3", 60);
        assertEquals(1, fake.delete("a", "missing"));
        assertEquals(1, fake.deletePrefix("snap:"));
        assertNull(fake.get("snap:x"));
        assertEquals("2", fake.get("b"));
        assertEquals(0, fake.deletePrefix("snap:"));
    }

    @Test
    void incrByFloatAccumulates() {
        FakeRedisService fake = new FakeRedisService();
        assertEquals(1.5, fake.incrByFloat("cost:day:2026-11-18", 1.5));
        assertEquals(2.25, fake.incrByFloat("cost:day:2026-11-18", 0.75));
        assertEquals(2.25, Double.parseDouble(fake.get("cost:day:2026-11-18")));
    }

    @Test
    void publishFansOutToAllSubscribers() throws Exception {
        FakeRedisService fake = new FakeRedisService();
        RedisService.PubSubSubscription s1 = fake.subscribe("sse:mirror");
        RedisService.PubSubSubscription s2 = fake.subscribe("sse:mirror");
        assertEquals(2, fake.publish("sse:mirror", "m1"));
        assertEquals("m1", s1.nextMessage(1));
        assertEquals("m1", s2.nextMessage(1));
        s1.close();
        assertEquals(1, fake.publish("sse:mirror", "m2"), "退订后扇出只剩 s2");
        assertEquals("m2", s2.nextMessage(1));
        s2.close();
    }

    @Test
    void subscriptionTimesOutWithNullWhenIdle() {
        FakeRedisService fake = new FakeRedisService();
        RedisService.PubSubSubscription s = fake.subscribe("sse:mirror");
        assertNull(s.nextMessage(0), "空闲订阅带超时轮询返回 null（对齐 Python get_message）");
        s.close();
    }

    @Test
    void lockIsMutuallyExclusiveAndTokenScoped() {
        FakeRedisService fake = new FakeRedisService();
        String token = fake.acquireLock("lock:tree:t1", 60, 0.2);
        assertTrue(token != null && !token.isEmpty());
        assertNull(fake.acquireLock("lock:tree:t1", 60, 0.05), "持锁期间他人抢不到");
        assertFalse(fake.releaseLock("lock:tree:t1", "wrong-token"), "token 错配不释放（防误删他人锁）");
        assertEquals(token, fake.get("lock:tree:t1"), "锁仍归原持有者");
        assertTrue(fake.releaseLock("lock:tree:t1", token), "token 匹配才释放");
        String again = fake.acquireLock("lock:tree:t1", 60, 0.2);
        assertTrue(again != null && !again.equals(token), "释放后可再抢（新 token）");
        assertTrue(fake.releaseLock("lock:tree:t1", again));
    }

    @Test
    void lockTtlBackstopFreesAbandonedLocks() {
        FakeRedisService fake = new FakeRedisService();
        String token = fake.acquireLock("lock:nightly", 60, 0.1);
        assertTrue(token != null);
        assertNull(fake.acquireLock("lock:nightly", 60, 0.02));
        // 持有者崩溃（无释放）→ TTL 过期 → 他人可抢（死锁兜底）。
        fake.expireImmediately("lock:nightly");
        String stolen = fake.acquireLock("lock:nightly", 60, 0.2);
        assertTrue(stolen != null && !stolen.equals(token));
        assertFalse(fake.releaseLock("lock:nightly", token), "旧 token 对新持有者无效");
        assertTrue(fake.releaseLock("lock:nightly", stolen));
    }

    @Test
    void lockAcquireGivesUpAfterTimeout() {
        FakeRedisService fake = new FakeRedisService();
        assertTrue(fake.acquireLock("lock:t", 60, 0.1) != null);
        assertNull(fake.acquireLock("lock:t", 60, 0.05), "等待超时返回 null（调用方决定跳过/放弃）");
    }

    @Test
    void failPingDrivesHealthErrorBranch() {
        FakeRedisService fake = new FakeRedisService();
        fake.ping();
        fake.failPing = true;
        assertThrows(IllegalStateException.class, fake::ping);
    }

    @Test
    void buildReturnsNullWhenDisabledAndFailsFastWhenUnreachable() {
        // disabled → null（全部治理面回退进程内）。
        Settings off = Settings.load(Map.of("REDIS_ENABLED", "false"), null);
        assertNull(RedisServices.build(off));
        // enabled + 不可达 → RedisServiceError（启用即承诺，启动 fail-fast）。
        Settings dead = Settings.load(Map.of(
                "REDIS_ENABLED", "true",
                "REDIS_URL", "redis://127.0.0.1:6390/0",
                "REDIS_SOCKET_TIMEOUT_SECONDS", "0.3"), null);
        RedisService.RedisServiceError e = assertThrows(
                RedisService.RedisServiceError.class, () -> RedisServices.build(dead));
        assertTrue(e.getMessage().contains("REDIS_ENABLED=true but Redis is unreachable"));
        // unix:// scheme 在 Java 侧显式拒绝并指路。
        Settings unix = Settings.load(Map.of(
                "REDIS_ENABLED", "true", "REDIS_URL", "unix:///tmp/sock"), null);
        RedisService.RedisServiceError ue = assertThrows(
                RedisService.RedisServiceError.class, () -> RedisServices.build(unix));
        assertTrue(ue.getMessage().contains("not supported"));
    }
}
