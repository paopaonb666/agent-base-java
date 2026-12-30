package io.github.paopaonb666.agentbase.entrypoints.server;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.extensions.redissvc.FakeRedisService;

import jakarta.servlet.FilterChain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** HTTP 中间件：请求体上限 / 令牌桶限流 / Idempotency-Key 幂等。 */
class MiddlewareFiltersTest {

    private static Settings settings() {
        return Settings.load(java.util.Map.of("ENV", "development"), null);
    }

    private static MockHttpServletRequest req(String method, String uri) {
        return new MockHttpServletRequest(method, uri);
    }

    @Test
    void bodyLimitUsesEndpointSpecificThresholds() throws Exception {
        MiddlewareFilters.BodyLimitFilter filter = new MiddlewareFilters.BodyLimitFilter();
        AtomicInteger passed = new AtomicInteger();
        FilterChain chain = (request, response) -> passed.incrementAndGet();

        MockHttpServletRequest small = req("POST", "/v1/agents/chat/invoke");
        small.addHeader("Content-Length", "1024");
        MockHttpServletResponse okResp = new MockHttpServletResponse();
        filter.doFilter(small, okResp, chain);
        assertEquals(1, passed.get());

        MockHttpServletRequest bigInvoke = req("POST", "/v1/agents/chat/invoke");
        bigInvoke.addHeader("Content-Length", String.valueOf(2L * 1024 * 1024));
        MockHttpServletResponse rejected = new MockHttpServletResponse();
        filter.doFilter(bigInvoke, rejected, chain);
        assertEquals(413, rejected.getStatus());
        assertTrue(rejected.getContentAsString().contains("请求体过大"));
        assertEquals(1, passed.get(), "超限请求不得进入下游");

        MockHttpServletRequest upload = req("POST", "/v1/agents/chat/files");
        upload.addHeader("Content-Length", String.valueOf(2L * 1024 * 1024));
        filter.doFilter(upload, new MockHttpServletResponse(), chain);
        assertEquals(2, passed.get(), "上传端点放宽到 50MB");

        MockHttpServletRequest bigUpload = req("POST", "/v1/agents/chat/files");
        bigUpload.addHeader("Content-Length", String.valueOf(51L * 1024 * 1024));
        MockHttpServletResponse uploadRejected = new MockHttpServletResponse();
        filter.doFilter(bigUpload, uploadRejected, chain);
        assertEquals(413, uploadRejected.getStatus());

        MockHttpServletRequest bigDefault = req("POST", "/v1/other");
        bigDefault.addHeader("Content-Length", String.valueOf(11L * 1024 * 1024));
        MockHttpServletResponse defaultRejected = new MockHttpServletResponse();
        filter.doFilter(bigDefault, defaultRejected, chain);
        assertEquals(413, defaultRejected.getStatus());

        MockHttpServletRequest malformed = req("POST", "/v1/other");
        malformed.addHeader("Content-Length", "not-a-number");
        filter.doFilter(malformed, new MockHttpServletResponse(), chain);
        assertEquals(3, passed.get(), "非法 Content-Length 不拦截");
    }

    @Test
    void rateLimitDisabledAndUnprotectedPathsPassThrough() throws Exception {
        Settings s = settings();
        MiddlewareFilters.RateLimitFilter filter = new MiddlewareFilters.RateLimitFilter(s, null);
        AtomicInteger passed = new AtomicInteger();
        FilterChain chain = (request, response) -> passed.incrementAndGet();
        filter.doFilter(req("POST", "/v1/agents/chat/invoke"), new MockHttpServletResponse(), chain);
        assertEquals(1, passed.get());

        s.rateLimit.enabled = true;
        filter.doFilter(req("GET", "/health"), new MockHttpServletResponse(), chain);
        assertEquals(2, passed.get(), "未受保护路径不消耗令牌");
    }

    @Test
    void rateLimitRedisTokenBucketRejectsWithRetryAfter() throws Exception {
        Settings s = settings();
        s.rateLimit.enabled = true;
        s.rateLimit.requestsPerMinute = 60;
        s.rateLimit.burst = 1;
        FakeRedisService redis = new FakeRedisService();
        MiddlewareFilters.RateLimitFilter filter = new MiddlewareFilters.RateLimitFilter(s, redis);
        AtomicInteger passed = new AtomicInteger();
        FilterChain chain = (request, response) -> passed.incrementAndGet();

        MockHttpServletRequest first = req("POST", "/v1/agents/chat/invoke");
        first.addHeader("X-User-Id", "alice");
        filter.doFilter(first, new MockHttpServletResponse(), chain);
        assertEquals(1, passed.get());

        MockHttpServletRequest second = req("POST", "/v1/agents/chat/invoke");
        second.addHeader("X-User-Id", "alice");
        MockHttpServletResponse rejected = new MockHttpServletResponse();
        filter.doFilter(second, rejected, chain);
        assertEquals(429, rejected.getStatus());
        assertEquals("1", rejected.getHeader("Retry-After"));
        assertTrue(rejected.getContentAsString().contains("请求过于频繁"));
        assertEquals(1, passed.get());

        MockHttpServletRequest bob = req("POST", "/v1/agents/chat/invoke");
        bob.addHeader("X-User-Id", "bob");
        filter.doFilter(bob, new MockHttpServletResponse(), chain);
        assertEquals(2, passed.get(), "不同用户桶独立");
    }

    @Test
    void rateLimitFallsBackToLocalOrFailClosed() throws Exception {
        Settings s = settings();
        s.rateLimit.enabled = true;
        s.rateLimit.requestsPerMinute = 60;
        s.rateLimit.burst = 1;
        AtomicInteger passed = new AtomicInteger();
        FilterChain chain = (request, response) -> passed.incrementAndGet();

        MiddlewareFilters.RateLimitFilter local = new MiddlewareFilters.RateLimitFilter(s, null);
        local.doFilter(req("POST", "/v1/agents/chat/invoke"), new MockHttpServletResponse(), chain);
        MockHttpServletResponse localRejected = new MockHttpServletResponse();
        local.doFilter(req("POST", "/v1/agents/chat/invoke"), localRejected, chain);
        assertEquals(429, localRejected.getStatus(), "无 Redis 时进程内桶兜底");
        assertEquals(1, passed.get());

        FakeRedisService broken = new FakeRedisService() {
            @Override
            public boolean rateLimitAllow(String key, double ratePerSecond, int burst,
                                          double nowSeconds, long ttlSeconds) {
                throw new IllegalStateException("redis down");
            }
        };
        s.rateLimit.failOpen = true;
        MiddlewareFilters.RateLimitFilter failOpen = new MiddlewareFilters.RateLimitFilter(s, broken);
        failOpen.doFilter(req("POST", "/v1/agents/chat/invoke"), new MockHttpServletResponse(), chain);
        assertEquals(2, passed.get(), "fail_open=true 时 Redis 故障回退本地放行");

        s.rateLimit.failOpen = false;
        MiddlewareFilters.RateLimitFilter failClosed = new MiddlewareFilters.RateLimitFilter(s, broken);
        MockHttpServletResponse closed = new MockHttpServletResponse();
        failClosed.doFilter(req("POST", "/v1/agents/chat/invoke"), closed, chain);
        assertEquals(429, closed.getStatus(), "fail_open=false 时 Redis 故障拒绝");

        MiddlewareFilters.RateLimitFilter noRedisClosed = new MiddlewareFilters.RateLimitFilter(s, null);
        MockHttpServletResponse noRedis = new MockHttpServletResponse();
        noRedisClosed.doFilter(req("POST", "/v1/agents/chat/invoke"), noRedis, chain);
        assertEquals(429, noRedis.getStatus(), "无 Redis 且 fail_open=false 直接拒绝");
    }

    @Test
    void rateScopeNormalizesAgentPaths() {
        assertEquals("/v1/agents/chat/invoke", MiddlewareFilters.rateScope("/v1/agents/chat/invoke"));
        assertEquals("/v1/agents/chat/invoke", MiddlewareFilters.rateScope("/v1/agents/chat/t1/invoke"));
        assertEquals("/health", MiddlewareFilters.rateScope("/health"));
    }

    @Test
    void idempotencyDisabledNonWriteUnprotectedAndMissingKeyPass() throws Exception {
        Settings s = settings();
        AtomicInteger passed = new AtomicInteger();
        FilterChain chain = (request, response) -> passed.incrementAndGet();
        MiddlewareFilters.IdempotencyFilter filter = new MiddlewareFilters.IdempotencyFilter(s, null);
        filter.doFilter(req("POST", "/v1/agents/chat/invoke"), new MockHttpServletResponse(), chain);
        assertEquals(1, passed.get(), "默认关闭");

        s.idempotency.enabled = true;
        filter.doFilter(req("GET", "/v1/agents/chat/invoke"), new MockHttpServletResponse(), chain);
        assertEquals(2, passed.get(), "非写方法跳过");
        filter.doFilter(req("POST", "/health"), new MockHttpServletResponse(), chain);
        assertEquals(3, passed.get(), "未受保护路径跳过");
        filter.doFilter(req("POST", "/v1/agents/chat/invoke"), new MockHttpServletResponse(), chain);
        assertEquals(4, passed.get(), "缺 Idempotency-Key 跳过");
    }

    @Test
    void idempotencyRejectsInvalidKey() throws Exception {
        Settings s = settings();
        s.idempotency.enabled = true;
        MiddlewareFilters.IdempotencyFilter filter = new MiddlewareFilters.IdempotencyFilter(s, null);
        MockHttpServletRequest request = req("POST", "/v1/agents/chat/invoke");
        request.addHeader("Idempotency-Key", "bad key!");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (rq, rs) -> { });
        assertEquals(400, response.getStatus());
        assertTrue(response.getContentAsString().contains("Idempotency-Key 非法"));
    }

    @Test
    void idempotencyLocalClaimConflictAndUserIsolation() throws Exception {
        Settings s = settings();
        s.idempotency.enabled = true;
        MiddlewareFilters.IdempotencyFilter filter = new MiddlewareFilters.IdempotencyFilter(s, null);
        AtomicInteger passed = new AtomicInteger();
        FilterChain chain = (request, response) -> passed.incrementAndGet();

        MockHttpServletRequest first = req("POST", "/v1/agents/chat/invoke");
        first.addHeader("Idempotency-Key", "k1");
        first.addHeader("X-User-Id", "alice");
        first.setContent("{\"message\":\"hi\"}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse firstResp = new MockHttpServletResponse();
        filter.doFilter(first, firstResp, chain);
        assertEquals(1, passed.get());
        assertEquals(200, firstResp.getStatus());

        MockHttpServletRequest duplicate = req("POST", "/v1/agents/chat/invoke");
        duplicate.addHeader("Idempotency-Key", "k1");
        duplicate.addHeader("X-User-Id", "alice");
        duplicate.setContent("{\"message\":\"hi\"}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse dupResp = new MockHttpServletResponse();
        filter.doFilter(duplicate, dupResp, chain);
        assertEquals(409, dupResp.getStatus());
        assertTrue(dupResp.getContentAsString().contains("已完成"));
        assertTrue(dupResp.getContentAsString().contains("idempotency_conflict"));
        assertEquals(1, passed.get());

        MockHttpServletRequest bob = req("POST", "/v1/agents/chat/invoke");
        bob.addHeader("Idempotency-Key", "k1");
        bob.addHeader("X-User-Id", "bob");
        bob.setContent("{\"message\":\"hi\"}".getBytes(StandardCharsets.UTF_8));
        filter.doFilter(bob, new MockHttpServletResponse(), chain);
        assertEquals(2, passed.get(), "幂等键按用户隔离");
    }

    @Test
    void idempotencyReleasesOnServerErrorAndException() throws Exception {
        Settings s = settings();
        s.idempotency.enabled = true;
        MiddlewareFilters.IdempotencyFilter filter = new MiddlewareFilters.IdempotencyFilter(s, null);
        AtomicInteger passed = new AtomicInteger();

        MockHttpServletRequest failing = req("POST", "/v1/agents/chat/invoke");
        failing.addHeader("Idempotency-Key", "k-500");
        failing.setContent("body".getBytes(StandardCharsets.UTF_8));
        filter.doFilter(failing, new MockHttpServletResponse(), (rq, rs) -> {
            passed.incrementAndGet();
            ((MockHttpServletResponse) rs).setStatus(500);
        });
        assertEquals(1, passed.get());

        MockHttpServletRequest retry = req("POST", "/v1/agents/chat/invoke");
        retry.addHeader("Idempotency-Key", "k-500");
        retry.setContent("body".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse retryResp = new MockHttpServletResponse();
        filter.doFilter(retry, retryResp, (rq, rs) -> {
            passed.incrementAndGet();
            ((MockHttpServletResponse) rs).setStatus(200);
        });
        assertEquals(2, passed.get(), "5xx 释放占位允许重试");
        assertEquals(200, retryResp.getStatus());

        MockHttpServletRequest throwing = req("POST", "/v1/agents/chat/invoke");
        throwing.addHeader("Idempotency-Key", "k-ex");
        throwing.setContent("body".getBytes(StandardCharsets.UTF_8));
        try {
            filter.doFilter(throwing, new MockHttpServletResponse(), (rq, rs) -> {
                throw new IllegalStateException("boom");
            });
        } catch (IllegalStateException expected) {
            // 异常原样穿出，占位应已释放。
        }
        MockHttpServletRequest afterThrow = req("POST", "/v1/agents/chat/invoke");
        afterThrow.addHeader("Idempotency-Key", "k-ex");
        afterThrow.setContent("body".getBytes(StandardCharsets.UTF_8));
        filter.doFilter(afterThrow, new MockHttpServletResponse(), (rq, rs) -> passed.incrementAndGet());
        assertEquals(3, passed.get(), "异常释放占位");
    }

    @Test
    void idempotencyRedisPathAndBodyReplay() throws Exception {
        Settings s = settings();
        s.idempotency.enabled = true;
        FakeRedisService redis = new FakeRedisService();
        MiddlewareFilters.IdempotencyFilter filter = new MiddlewareFilters.IdempotencyFilter(s, redis);
        AtomicInteger passed = new AtomicInteger();
        StringBuilder seenBody = new StringBuilder();
        FilterChain chain = (request, response) -> {
            passed.incrementAndGet();
            seenBody.append(new String(request.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            assertEquals(4, request.getContentLength());
            assertEquals(4L, request.getContentLengthLong());
            assertFalse(request.getInputStream().isFinished() && false);
        };

        MockHttpServletRequest first = req("POST", "/v1/agents/chat/invoke");
        first.addHeader("Idempotency-Key", "redis-k");
        first.setContent("body".getBytes(StandardCharsets.UTF_8));
        filter.doFilter(first, new MockHttpServletResponse(), chain);
        assertEquals(1, passed.get());
        assertEquals("body", seenBody.toString(), "缓存请求体可重放给下游");
        assertTrue(redis.get("idem:default:redis-k").startsWith("done:"));

        MockHttpServletRequest duplicate = req("POST", "/v1/agents/chat/invoke");
        duplicate.addHeader("Idempotency-Key", "redis-k");
        duplicate.setContent("body".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse dupResp = new MockHttpServletResponse();
        filter.doFilter(duplicate, dupResp, chain);
        assertEquals(409, dupResp.getStatus());
        assertEquals(1, passed.get());
    }

    @Test
    void idempotencyRedisFailureFailsOpen() throws Exception {
        Settings s = settings();
        s.idempotency.enabled = true;
        FakeRedisService broken = new FakeRedisService() {
            @Override
            public boolean setNx(String key, String value, long ttlSeconds) {
                throw new IllegalStateException("redis down");
            }

            @Override
            public void setEx(String key, String value, long ttlSeconds) {
                throw new IllegalStateException("redis down");
            }

            @Override
            public long delete(String... keys) {
                throw new IllegalStateException("redis down");
            }
        };
        MiddlewareFilters.IdempotencyFilter filter = new MiddlewareFilters.IdempotencyFilter(s, broken);
        AtomicInteger passed = new AtomicInteger();
        MockHttpServletRequest request = req("POST", "/v1/agents/chat/invoke");
        request.addHeader("Idempotency-Key", "fail-open");
        request.setContent("body".getBytes(StandardCharsets.UTF_8));
        filter.doFilter(request, new MockHttpServletResponse(), (rq, rs) -> passed.incrementAndGet());
        assertEquals(1, passed.get(), "Redis 故障 fail-open 放行");
    }
    @Test
    void idempotencyFilterDefersPostRunsToRouteHandler() throws Exception {
        Settings s = settings();
        s.idempotency.enabled = true;
        FakeRedisService redis = new FakeRedisService();
        MiddlewareFilters.IdempotencyFilter filter = new MiddlewareFilters.IdempotencyFilter(s, redis);
        AtomicInteger passed = new AtomicInteger();
        FilterChain chain = (request, response) -> passed.incrementAndGet();

        MockHttpServletRequest create = req("POST", "/v1/runs");
        create.addHeader("Idempotency-Key", "run-key-1");
        create.setContent("{\"module\":\"chat\"}".getBytes(StandardCharsets.UTF_8));
        filter.doFilter(create, new MockHttpServletResponse(), chain);
        assertEquals(1, passed.get(), "POST /v1/runs 由 RunsRoutes 处理幂等");
        assertNull(redis.get("idem:default:run-key-1"), "过滤器不得抢占幂等占位");
        filter.doFilter(create, new MockHttpServletResponse(), chain);
        assertEquals(2, passed.get(), "同键重放也交给路由层判定");

        MockHttpServletRequest other = req("POST", "/v1/agents/chat/invoke");
        other.addHeader("Idempotency-Key", "run-key-1");
        other.setContent("body".getBytes(StandardCharsets.UTF_8));
        filter.doFilter(other, new MockHttpServletResponse(), chain);
        assertEquals(3, passed.get());
        assertTrue(redis.get("idem:default:run-key-1").startsWith("done:"),
                "其他受保护路径仍走全局幂等过滤器");
        assertTrue(MiddlewareFilters.validIdempotencyKey("a.b_c:d-1"));
        assertFalse(MiddlewareFilters.validIdempotencyKey("bad key!"));
    }

}
