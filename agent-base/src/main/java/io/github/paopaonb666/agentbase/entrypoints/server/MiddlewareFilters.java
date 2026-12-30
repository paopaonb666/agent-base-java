package io.github.paopaonb666.agentbase.entrypoints.server;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.paopaonb666.agentbase.core.RedisKeys;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.extensions.Metrics;
import io.github.paopaonb666.agentbase.extensions.redissvc.RedisService;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

/**
 * HTTP 中间件：限流与幂等键（WP1 条目 29/30/93）。
 *
 * <p>两者默认关闭（{@code RATE_LIMIT_ENABLED} / {@code IDEMPOTENCY_ENABLED=false}）：
 * 关闭时不挂载、零 Redis 往返。开启后：
 * <ul>
 *   <li>限流：按 {@code user_id} + 归一化路径做令牌桶（Redis Lua 原子；Redis
 *       缺席或故障按 {@code RATE_LIMIT_FAIL_OPEN} 回退进程内或放行）；超限
 *       429 + {@code Retry-After}。</li>
 *   <li>幂等：受保护路径的写请求带 {@code Idempotency-Key} 时 {@code SET NX EX}
 *       占位；重复键返回 409（处理中/已完成），完成后写结果指针，5xx/异常
 *       释放占位允许重试；Redis 故障 fail-open。</li>
 * </ul>
 */
public final class MiddlewareFilters {

    private static final Logger LOG = LoggerFactory.getLogger(MiddlewareFilters.class);
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();
    private static final Pattern IDEMPOTENCY_KEY_RE =
            Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final java.util.Set<String> WRITE_METHODS =
            java.util.Set.of("POST", "PUT", "PATCH", "DELETE");

    private MiddlewareFilters() {}

    private static void writeJson(HttpServletResponse resp, int status, Map<String, Object> body)
            throws IOException {
        resp.setStatus(status);
        resp.setContentType("application/json; charset=utf-8");
        resp.getWriter().write(JSON.writeValueAsString(body));
    }

    /** 幂等键合法字符（RunsRoutes 复用同一口径）。 */
    public static boolean validIdempotencyKey(String rawKey) {
        return rawKey != null && IDEMPOTENCY_KEY_RE.matcher(rawKey).matches();
    }

    /** 把具体路径归一化为端点模板，避免按 thread_id 分桶导致基数爆炸。 */
    static String rateScope(String path) {
        String[] parts = path.split("/");
        List<String> nonEmpty = new ArrayList<>();
        for (String part : parts) {
            if (!part.isEmpty()) {
                nonEmpty.add(part);
            }
        }
        if (nonEmpty.size() >= 4 && "v1".equals(nonEmpty.get(0)) && "agents".equals(nonEmpty.get(1))) {
            return "/v1/agents/" + nonEmpty.get(2) + "/" + nonEmpty.get(nonEmpty.size() - 1);
        }
        return path;
    }

    /** 请求体上限（WP2 条目 86）：默认 10MB；上传 50MB；invoke/continue/resume 1MB。 */
    public static final class BodyLimitFilter implements Filter {
        public static final long MAX_BODY_BYTES = 10L * 1024 * 1024;
        public static final long UPLOAD_BODY_BYTES = 50L * 1024 * 1024;
        public static final long INVOKE_BODY_BYTES = 1L * 1024 * 1024;

        static long limitFor(String path) {
            if (path.endsWith("/files")) {
                return UPLOAD_BODY_BYTES;
            }
            if (path.endsWith("/invoke") || path.endsWith("/continue") || path.endsWith("/resume")) {
                return INVOKE_BODY_BYTES;
            }
            return MAX_BODY_BYTES;
        }

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            HttpServletRequest req = (HttpServletRequest) request;
            HttpServletResponse resp = (HttpServletResponse) response;
            String raw = req.getHeader("Content-Length");
            if (raw != null && raw.matches("\\d+")) {
                long length;
                try {
                    length = Long.parseLong(raw);
                } catch (NumberFormatException e) {
                    length = 0;
                }
                long limit = limitFor(req.getRequestURI());
                if (length > limit) {
                    writeJson(resp, 413, Map.of(
                            "detail", "请求体过大：> " + limit + " 字节",
                            "code", ErrorCode.BAD_REQUEST.wire()));
                    return;
                }
            }
            chain.doFilter(request, response);
        }
    }

    /** 令牌桶限流（WP1 条目 29）：Redis 原子桶 + 进程内兜底。 */
    public static final class RateLimitFilter implements Filter {
        private final Settings settings;
        private final RedisService redis;
        private final Map<String, double[]> local = new ConcurrentHashMap<>();

        public RateLimitFilter(Settings settings, RedisService redis) {
            this.settings = settings;
            this.redis = redis;
        }

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            HttpServletRequest req = (HttpServletRequest) request;
            HttpServletResponse resp = (HttpServletResponse) response;
            Settings.RateLimitSettings cfg = settings.rateLimit;
            if (!cfg.enabled) {
                chain.doFilter(request, response);
                return;
            }
            String path = req.getRequestURI();
            if (cfg.protectedPrefixes.stream().noneMatch(path::startsWith)) {
                chain.doFilter(request, response);
                return;
            }
            String userId = req.getHeader("X-User-Id");
            if (userId == null || userId.isEmpty()) {
                userId = "default";
            }
            String key = RedisKeys.rateLimit(rateScope(path), userId);
            if (!allow(cfg, key)) {
                Metrics.server().inc("rate_limit_rejected_total");
                int retryAfter = Math.max(1, (int) Math.ceil(60.0 / cfg.requestsPerMinute));
                resp.setHeader("Retry-After", String.valueOf(retryAfter));
                writeJson(resp, 429, Map.of(
                        "detail", "请求过于频繁，请稍后再试",
                        "code", ErrorCode.RATE_LIMITED.wire()));
                return;
            }
            chain.doFilter(request, response);
        }

        private boolean allow(Settings.RateLimitSettings cfg, String key) {
            double rate = cfg.requestsPerMinute / 60.0;
            if (redis != null) {
                try {
                    return redis.rateLimitAllow(key, rate, cfg.burst,
                            System.currentTimeMillis() / 1000.0, 60);
                } catch (RuntimeException e) {
                    LOG.warn("rate limit: Redis 不可用，按 fail_open={} 回退", cfg.failOpen, e);
                    Metrics.server().inc("rate_limit_redis_fallback_total");
                    if (!cfg.failOpen) {
                        return false;
                    }
                }
            } else if (!cfg.failOpen) {
                return false;
            }
            return allowLocal(key, rate, cfg.burst);
        }

        private boolean allowLocal(String key, double rate, int burst) {
            double now = System.nanoTime() / 1_000_000_000.0;
            double[] cell = local.computeIfAbsent(key, k -> new double[]{burst, now});
            synchronized (cell) {
                double tokens = Math.min(burst, cell[0] + Math.max(0.0, now - cell[1]) * rate);
                boolean allowed = tokens >= 1.0;
                if (allowed) {
                    tokens -= 1.0;
                }
                cell[0] = tokens;
                cell[1] = now;
                if (local.size() > 4096) {
                    String oldest = null;
                    double oldestTs = Double.MAX_VALUE;
                    for (Map.Entry<String, double[]> e : local.entrySet()) {
                        if (e.getValue()[1] < oldestTs) {
                            oldestTs = e.getValue()[1];
                            oldest = e.getKey();
                        }
                    }
                    if (oldest != null) {
                        local.remove(oldest);
                    }
                }
                return allowed;
            }
        }
    }

    /** {@code Idempotency-Key} 幂等占位（WP1 条目 30/132）。 */
    public static final class IdempotencyFilter implements Filter {
        private final Settings settings;
        private final RedisService redis;
        private final Map<String, LocalEntry> local = new ConcurrentHashMap<>();

        private record LocalEntry(String value, long expiresAtMillis) {}

        public IdempotencyFilter(Settings settings, RedisService redis) {
            this.settings = settings;
            this.redis = redis;
        }

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            HttpServletRequest req = (HttpServletRequest) request;
            HttpServletResponse resp = (HttpServletResponse) response;
            Settings.IdempotencySettings cfg = settings.idempotency;
            if (!cfg.enabled || !WRITE_METHODS.contains(req.getMethod())) {
                chain.doFilter(request, response);
                return;
            }
            String path = req.getRequestURI();
            if (cfg.protectedPrefixes.stream().noneMatch(path::startsWith)) {
                chain.doFilter(request, response);
                return;
            }
            // POST /v1/runs 的幂等键需要返回同一 run_id/异体 409 语义，由
            // RunsRoutes 按 run_id 指针实现（v3 §7.3），过滤器不抢先占位。
            if ("POST".equals(req.getMethod()) && "/v1/runs".equals(path)) {
                chain.doFilter(request, response);
                return;
            }
            String rawKey = req.getHeader("Idempotency-Key");
            if (rawKey == null || rawKey.strip().isEmpty()) {
                chain.doFilter(request, response);
                return;
            }
            rawKey = rawKey.strip();
            if (!validIdempotencyKey(rawKey)) {
                writeJson(resp, 400, Map.of(
                        "detail", "Idempotency-Key 非法：仅允许字母/数字/点/下划线/冒号/连字符，1-128 字符",
                        "code", ErrorCode.BAD_REQUEST.wire()));
                return;
            }
            CachedBodyRequest cached = new CachedBodyRequest(req);
            String fingerprint = sha256Hex(req.getMethod() + "\n" + path + "\n",
                    cached.body());
            String userId = req.getHeader("X-User-Id");
            if (userId == null || userId.isEmpty()) {
                userId = "default";
            }
            String key = RedisKeys.idempotency(rawKey, userId);
            int ttl = cfg.ttlSeconds;
            ClaimResult claim = claim(key, fingerprint, ttl);
            if (!claim.claimed()) {
                Metrics.server().inc("idempotency_conflicts_total");
                String detail = claim.existing().startsWith("done:")
                        ? "该 Idempotency-Key 已完成，请勿重复提交"
                        : "该 Idempotency-Key 的请求正在处理中";
                writeJson(resp, 409, Map.of("detail", detail, "code", ErrorCode.IDEMPOTENCY_CONFLICT.wire()));
                return;
            }
            try {
                chain.doFilter(cached, response);
            } catch (IOException | ServletException | RuntimeException e) {
                release(key, ttl);
                throw e;
            }
            int status = resp.getStatus();
            if (status >= 500 || status == 0) {
                release(key, ttl);
            } else {
                complete(key, fingerprint, status, ttl);
            }
        }

        private record ClaimResult(boolean claimed, String existing) {}

        private ClaimResult claim(String key, String fingerprint, int ttl) {
            String value = "pending:" + fingerprint;
            if (redis != null) {
                try {
                    if (redis.setNx(key, value, ttl)) {
                        return new ClaimResult(true, "");
                    }
                    String existing = redis.get(key);
                    return new ClaimResult(false, existing == null ? "" : existing);
                } catch (RuntimeException e) {
                    LOG.warn("idempotency: Redis 不可用，放行请求", e);
                    Metrics.server().inc("idempotency_redis_fallback_total");
                    return new ClaimResult(true, "");
                }
            }
            long now = System.currentTimeMillis();
            LocalEntry existing = local.get(key);
            if (existing != null && existing.expiresAtMillis() > now) {
                return new ClaimResult(false, existing.value());
            }
            local.put(key, new LocalEntry(value, now + ttl * 1000L));
            return new ClaimResult(true, "");
        }

        private void complete(String key, String fingerprint, int status, int ttl) {
            String value = "done:" + fingerprint + ":" + status;
            if (redis != null) {
                try {
                    redis.setEx(key, value, ttl);
                } catch (RuntimeException e) {
                    LOG.warn("idempotency: 结果指针写回失败（TTL 兜底过期）", e);
                }
                return;
            }
            local.put(key, new LocalEntry(value, System.currentTimeMillis() + ttl * 1000L));
        }

        private void release(String key, int ttl) {
            if (redis != null) {
                try {
                    redis.delete(key);
                } catch (RuntimeException e) {
                    LOG.warn("idempotency: 占位释放失败（TTL 兜底过期）", e);
                }
                return;
            }
            local.remove(key);
        }

        private static String sha256Hex(String prefix, byte[] body) {
            try {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                digest.update(prefix.getBytes(StandardCharsets.UTF_8));
                digest.update(body);
                StringBuilder hex = new StringBuilder();
                for (byte b : digest.digest()) {
                    hex.append(Character.forDigit((b >> 4) & 0xF, 16))
                            .append(Character.forDigit(b & 0xF, 16));
                }
                return hex.toString();
            } catch (Exception e) {
                throw new IllegalStateException("SHA-256 不可用", e);
            }
        }
    }

    /** 缓存请求体以便幂等指纹计算后仍可重放给下游。 */
    static final class CachedBodyRequest extends HttpServletRequestWrapper {
        private final byte[] body;

        CachedBodyRequest(HttpServletRequest request) throws IOException {
            super(request);
            this.body = request.getInputStream().readAllBytes();
        }

        byte[] body() {
            return body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream input = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public boolean isFinished() {
                    return input.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener readListener) {
                    // 同步读取模型：无需异步监听。
                }

                @Override
                public int read() {
                    return input.read();
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    return input.read(b, off, len);
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }
    }
}
