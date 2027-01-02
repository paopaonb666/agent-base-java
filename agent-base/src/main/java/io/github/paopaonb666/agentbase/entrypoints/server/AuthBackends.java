package io.github.paopaonb666.agentbase.entrypoints.server;

import io.github.paopaonb666.agentbase.core.config.Settings;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * 身份作用域（S1 / P0-5）：可插拔的 {@code AuthBackend} + 默认 HMAC 头实现。
 *
 * <p>所有用户作用域端点（记忆 / 文件 / 会话线程）都通过统一入口取得
 * 身份，不再逐个端点手写校验——这是 S1 的结构性修复之一：身份解析只有
 * 一条路径，遗漏只会发生在"忘记声明"，而不是"校验逻辑抄漏了一半"。
 *
 * <p>默认实现 {@code HmacHeaderAuth}：
 * <ul>
 *   <li>{@code X-User-Id} 头缺省为 {@code default}；白名单正则与
 *       X-Request-ID 相同（该值进记忆表与日志，非法值以 400 拒绝而不是
 *       静默替换）。</li>
 *   <li>配置了 {@code MEMORY_AUTH_SECRET} 后必须附带
 *       {@code X-User-Sig = HMAC-SHA256(message, secret)}（hex），否则 401。
 *       防重放（C2）默认开启（300s）：{@code message = user_id + "\n" +
 *       X-User-Timestamp + "\n" + X-User-Nonce}，时间戳必须是 unix 秒且
 *       落在 {@code now ± 窗口} 内；带 nonce 的请求在进程内记录指纹，
 *       窗口期内重复出现即 401（重放拒绝）。窗口设 0 退回仅覆盖 user_id
 *       的旧方案（不推荐）。</li>
 * </ul>
 *
 * <p>nonce 重放缓存口径（ADR-012 Java 对等移植）：装配了 Redis 时指纹经
 * {@code SET nonce:{user_id}:{nonce} NX EX 2×窗口} 跨 worker 共享（键含
 * user_id：签名本身绑定 user_id，按用户分键不影响防重放语义，还避免跨
 * 用户误伤）；Redis 故障回退进程内 LRU（方向安全：最多少拦一次跨 worker
 * 重放）。本地 LRU 的键同样含 user 维度（对齐审查修复 P2-3 的语义——
 * 跨用户撞同一 nonce 值不再误伤）。未装配 Redis 是单进程口径。
 *
 * <p>对应 Python 侧 {@code entrypoints/server/auth.py}，逐行移植。
 */
public final class AuthBackends {

    private AuthBackends() {}

    // 客户端提供的 X-Request-ID / X-User-Id 必须通过此白名单，否则拒绝并
    // 另发新 id：该值会被回显到响应头并写进每条日志，放行任意字符串等于
    // 允许伪造日志行 / 触发非法响应头。
    public static final Pattern REQUEST_ID_RE = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    /** 从请求解析用户作用域身份；认证失败抛 {@link HttpError}（401/400）。 */
    public interface AuthBackend {

        /** @param headers 请求头视图（大小写不敏感由调用方保证） */
        String authenticate(String userIdHeader, String sigHeader, String timestampHeader,
                            String nonceHeader, Settings settings);

        /** 解析完整身份（租户/角色/作用域）；旧实现默认单租户 user 身份。 */
        default io.github.paopaonb666.agentbase.core.security.Identity resolve(
                String userIdHeader, String sigHeader, String timestampHeader,
                String nonceHeader, Settings settings) {
            String userId = authenticate(userIdHeader, sigHeader, timestampHeader, nonceHeader, settings);
            String tenant = settings == null ? "default" : settings.governance.tenantDefault;
            return new io.github.paopaonb666.agentbase.core.security.Identity(
                    tenant, userId, java.util.Set.of("user"), java.util.Set.of(),
                    settings == null ? "hmac" : settings.governance.authMode);
        }
    }

    /**
     * 无鉴权部署判定（#196/旧 #224）：MEMORY_AUTH_SECRET 为空时 HMAC
     * 整层跳过，所有请求都落 default 用户、共享同一份记忆/画像/知识库
     * ——本机开发无感，端口一旦暴露即隐私事故。production 已由
     * ensureProductionReady 强制 secret；development 启动时必须以醒目
     * 横幅提示（组合根调用，这里只给判定，方便测试锁定条件）。
     */
    public static boolean unauthenticatedDeployment(Settings settings) {
        return settings.memory.enabled && settings.memory.authSecret.isBlank();
    }

    /** 身份模式：配置了 MEMORY_AUTH_SECRET 为 hmac-signed，否则为 unsigned-dev。 */
    public static String identityMode(Settings settings) {
        return settings.memory.authSecret.isBlank() ? "unsigned-dev" : "hmac-signed";
    }

    /** 未签名 dev 身份判定（不依赖 memory.enabled：鉴权层只看 secret 是否为空）。 */
    public static boolean unsignedDevIdentity(Settings settings) {
        return settings.memory.authSecret.isBlank();
    }

    /** 未签名 dev 身份启动 WARN 文案（DoD4：不得作为交付证据）。 */
    public static String unsignedDevBanner() {
        return "identity_mode=unsigned-dev：MEMORY_AUTH_SECRET 未配置，仅限单机开发，不得作为安全验收证据；"
                + "生产/交付环境必须配置签名密钥。";
    }

    /**
     * 重放防护弱模式判定（#112）：配了 secret 但窗口为 0 时，防重放退化
     * 为仅签 user_id（时间戳/nonce 记账全跳过，签名可无限重放）。合法配置
     * 不拒启——只要求组合根启动时醒目提示（与 #196 横幅同款先例）。
     */
    public static boolean weakReplayMode(Settings settings) {
        return settings.memory.enabled && !settings.memory.authSecret.isBlank()
                && settings.memory.authReplayWindowSeconds == 0;
    }

    /** 重放防护弱模式的启动横幅文案（给修复指引）。 */
    public static String weakReplayBanner() {
        return """
                ----------------------------------------------------------------------
                ⚠ 重放防护弱模式（MEMORY_AUTH_REPLAY_WINDOW_SECONDS=0）：HMAC 仍生效，
                  但时间戳+nonce 防重放被关闭——同一签名可无限重放。如需完整防护，
                  设置一个大于 0 的窗口（如 300 秒）。
                ----------------------------------------------------------------------""";
    }

    /** 无鉴权部署的启动横幅文案（醒目、可执行）。 */
    public static String unauthenticatedBanner() {
        return """
                ----------------------------------------------------------------------
                ⚠ 鉴权未配置（MEMORY_AUTH_SECRET 为空）：所有请求都按 default 用户
                  处理，共享同一份记忆/画像/知识库。本机开发无碍；端口一旦对外
                  暴露即隐私事故。生产部署必须设置 MEMORY_AUTH_SECRET（客户端
                  需带 X-User-Sig = HMAC-SHA256(user_id\\ntimestamp\\nnonce, secret)）。
                ----------------------------------------------------------------------""";
    }

    /** 默认实现：X-User-Id + X-User-Sig HMAC 校验（含时间戳/nonce 防重放）。 */
    public static final class HmacHeaderAuth implements AuthBackend {

        private static final org.slf4j.Logger LOG =
                org.slf4j.LoggerFactory.getLogger(HmacHeaderAuth.class);

        private final int replayCacheLimit;
        /**
         * Redis 治理状态外置句柄（ADR-012）：null = 单进程口径（本地 LRU）。
         * 经组合根（ServerConfiguration.authBackend）注入，测试可直接传
         * FakeRedisService。
         */
        private final io.github.paopaonb666.agentbase.extensions.redissvc.RedisService redis;
        // nonce 重放缓存按实例持有（每应用构造一个后端实例，生命周期与
        // 进程一致）；LRU 上限防止长期运行下的无界增长。键 = user_id + NUL
        // + nonce（含用户维度：跨用户撞同一 nonce 值不误伤——P2-3 修复语义）。
        private final Map<String, Double> seenNonces = new LinkedHashMap<>();
        private final Object lock = new Object();
        // LRU 淘汰计数（#207）：容量不足被挤出的指纹数——持续增长意味着
        // 容量偏小（Redis 装配后本路径只在 Redis 故障回退时使用）。
        private final AtomicLong evictionCount = new AtomicLong();

        public HmacHeaderAuth() {
            this(4096, null);
        }

        public HmacHeaderAuth(int replayCacheLimit) {
            this(replayCacheLimit, null);
        }

        /** 注入 Redis 指纹存储（null = 单进程口径）。 */
        public HmacHeaderAuth(int replayCacheLimit,
                io.github.paopaonb666.agentbase.extensions.redissvc.RedisService redis) {
            this.replayCacheLimit = replayCacheLimit;
            this.redis = redis;
        }

        @Override
        public String authenticate(String userIdHeader, String sigHeader, String timestampHeader,
                                   String nonceHeader, Settings settings) {
            return authenticate(userIdHeader, sigHeader, timestampHeader, nonceHeader, settings,
                    System.currentTimeMillis() / 1000.0);
        }

        /** 同上，时钟可注入（窗口/过期边界测试用；生产路径语义不变）。 */
        String authenticate(String userIdHeader, String sigHeader, String timestampHeader,
                            String nonceHeader, Settings settings, double nowSeconds) {
            String userId;
            if (userIdHeader == null || userIdHeader.isEmpty()) {
                userId = "default";
            } else if (!REQUEST_ID_RE.matcher(userIdHeader).matches()) {
                throw new HttpError(400, ErrorCode.BAD_REQUEST,
                        "X-User-Id 非法：仅允许字母/数字/点/下划线/连字符，1-64 字符");
            } else {
                userId = userIdHeader;
            }
            String secret = settings.memory.authSecret.value().strip();
            // 密钥轮换窗口（WP4 条目 126）：MEMORY_AUTH_SECRET 支持逗号分隔多个
            // 密钥，任一匹配即通过；新密钥放首位、旧密钥保留至窗口结束。
            java.util.List<String> secrets = new java.util.ArrayList<>();
            for (String part : secret.split(",")) {
                if (!part.strip().isEmpty()) {
                    secrets.add(part.strip());
                }
            }
            if (!secrets.isEmpty()) {
                long window = settings.memory.authReplayWindowSeconds;
                String timestamp = "";
                String nonce = "";
                if (window > 0) {
                    timestamp = timestampHeader == null ? "" : timestampHeader;
                    if (timestamp.isEmpty()) {
                        throw new HttpError(401, ErrorCode.UNAUTHORIZED,
                                "缺少 X-User-Timestamp：该部署已启用防重放时间窗");
                    }
                    long ts;
                    try {
                        ts = Long.parseLong(timestamp.trim());
                    } catch (NumberFormatException e) {
                        throw new HttpError(401, ErrorCode.UNAUTHORIZED, "X-User-Timestamp 必须是 unix 秒（整数）");
                    }
                    if (Math.abs(nowSeconds - ts) > window) {
                        throw new HttpError(401, ErrorCode.UNAUTHORIZED,
                                "X-User-Timestamp 超出容忍窗口：请求已过期或时钟漂移过大");
                    }
                    String rawNonce = nonceHeader == null ? "" : nonceHeader;
                    if (!rawNonce.isEmpty()) {
                        if (!REQUEST_ID_RE.matcher(rawNonce).matches()) {
                            throw new HttpError(400, ErrorCode.BAD_REQUEST,
                                    "X-User-Nonce 非法：仅允许字母/数字/点/下划线/连字符，1-64 字符");
                        }
                        nonce = rawNonce;
                    }
                    // 审查 F-06：无 nonce 的合法签名在时间窗内可自由重放（防重放
                    // 记账只在带 nonce 时进行）——production 强制要求携带；
                    // development 保持兼容（既有用例锁定「空 nonce 合法」，全部
                    // 跑在默认 development 下）。Java 对 Python 的单边分歧，
                    // 登记 docs/reference-differences.md。
                    if (nonce.isEmpty() && "production".equals(settings.env)) {
                        throw new HttpError(401, ErrorCode.UNAUTHORIZED,
                                "缺少 X-User-Nonce：生产环境已启用防重放（时间窗内必须携带一次性 nonce）");
                    }
                    String message = userId + "\n" + timestamp + "\n" + nonce;
                    verifySignature(sigHeader, secrets, message);
                    if (!nonce.isEmpty()) {
                        // 通过了签名校验才记账/查账：错签名的 nonce 不占用缓存。
                        rejectReplay(userId, nonce, ts + 2.0 * window, nowSeconds);
                    }
                } else {
                    verifySignature(sigHeader, secrets, userId);
                }
            }
            return userId;
        }

        private static void verifySignature(String sigHeader, java.util.List<String> secrets, String message) {
            String sig = sigHeader == null ? "" : sigHeader;
            boolean matched = false;
            for (String candidate : secrets) {
                String expected = hmacSha256Hex(candidate, message);
                // 常量时间比较（对应 hmac.compare_digest 的防时序语义）。
                if (java.security.MessageDigest.isEqual(
                        sig.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8))) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                throw new HttpError(401, ErrorCode.UNAUTHORIZED, "X-User-Sig 缺失或不正确：该部署已启用记忆身份鉴权");
            }
        }

        /**
         * 窗口期内的 nonce 只允许出现一次；过期指纹视作新请求。
         *
         * <p>Redis 在场时指纹跨 worker 共享（{@code SET NX EX} 抢占语义：
         * 写入成功 = 首次出现，写入失败 = 窗口内已存在 → 401）；Redis 故障
         * 回退进程内 LRU。对齐 Python {@code _reject_replay}。
         */
        private void rejectReplay(String userId, String nonce, double expiresAt, double nowSeconds) {
            if (redis != null) {
                try {
                    boolean claimed = redis.setNx(io.github.paopaonb666.agentbase.core.RedisKeys.nonce(userId, nonce), "1",
                            (long) (2 * (expiresAt - nowSeconds)));
                    if (!claimed) {
                        throw new HttpError(401, ErrorCode.UNAUTHORIZED, "X-User-Nonce 已使用：重放被拒绝");
                    }
                    return;
                } catch (HttpError e) {
                    throw e;
                } catch (RuntimeException e) {
                    LOG.warn("auth: Redis nonce 防重放不可用，回退进程内 LRU", e);
                }
            }
            noteLocalReplay(userId, nonce, expiresAt, nowSeconds);
        }

        /** 进程内 LRU 口径（单进程部署 / Redis 故障回退；键含 user 维度）。 */
        private void noteLocalReplay(String userId, String nonce, double expiresAt, double nowSeconds) {
            String localKey = userId + "\u0000" + nonce;
            synchronized (lock) {
                Double seenUntil = seenNonces.get(localKey);
                if (seenUntil != null && seenUntil > nowSeconds) {
                    throw new HttpError(401, ErrorCode.UNAUTHORIZED, "X-User-Nonce 已使用：重放被拒绝");
                }
                seenNonces.remove(localKey);
                seenNonces.put(localKey, expiresAt);
                while (seenNonces.size() > replayCacheLimit) {
                    String eldest = seenNonces.keySet().iterator().next();
                    seenNonces.remove(eldest);
                    evictionCount.incrementAndGet();
                }
            }
        }

        /** LRU 淘汰累计次数（#207）：观测缓存容量是否偏小的进程内指标。 */
        public long nonceEvictionCount() {
            return evictionCount.get();
        }

        @Override
        public io.github.paopaonb666.agentbase.core.security.Identity resolve(
                String userIdHeader, String sigHeader, String timestampHeader,
                String nonceHeader, Settings settings) {
            String userId = authenticate(userIdHeader, sigHeader, timestampHeader, nonceHeader, settings);
            String tenant = settings == null || settings.governance.tenantDefault.isBlank()
                    ? "default" : settings.governance.tenantDefault;
            return new io.github.paopaonb666.agentbase.core.security.Identity(
                    tenant, userId, java.util.Set.of("user"), java.util.Set.of(), "hmac");
        }

        /** HMAC-SHA256 hex 小写（与 Python hmac.new(...).hexdigest() 一致）。 */
        public static String hmacSha256Hex(String secret, String message) {
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                byte[] digest = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder(digest.length * 2);
                for (byte b : digest) {
                    sb.append(String.format("%02x", b));
                }
                return sb.toString();
            } catch (Exception e) {
                throw new IllegalStateException("HMAC-SHA256 不可用", e);
            }
        }
    }

    /**
     * API Key 认证：AUTH_MODE=api_key；配置 AUTH_API_KEYS JSON：
     * {"<key>":{"tenant_id":"t","user_id":"u","roles":["user"]}} 或数组形式。
     * 客户端通过 Authorization: Bearer / X-API-Key 发送，由 IdentityFilter 提取。
     */
    public static final class ApiKeyAuth implements AuthBackend {

        private record KeyEntry(String key, String tenantId, String userId, java.util.Set<String> roles) {}

        private final java.util.List<KeyEntry> entries;

        public ApiKeyAuth(Settings settings) {
            this.entries = parse(settings == null ? "" : settings.governance.apiKeysJson);
        }

        public ApiKeyAuth(String apiKeysJson) {
            this.entries = parse(apiKeysJson);
        }

        private static java.util.List<KeyEntry> parse(String json) {
            if (json == null || json.isBlank()) {
                return java.util.List.of();
            }
            try {
                com.fasterxml.jackson.databind.JsonNode root =
                        new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
                java.util.List<KeyEntry> out = new java.util.ArrayList<>();
                if (root.isObject()) {
                    root.fields().forEachRemaining(e -> {
                        var n = e.getValue();
                        java.util.Set<String> roles = new java.util.LinkedHashSet<>();
                        if (n.has("roles") && n.get("roles").isArray()) {
                            n.get("roles").forEach(r -> roles.add(r.asText()));
                        }
                        out.add(new KeyEntry(e.getKey(), n.path("tenant_id").asText("default"),
                                n.path("user_id").asText("default"), roles));
                    });
                } else if (root.isArray()) {
                    for (var n : root) {
                        java.util.Set<String> roles = new java.util.LinkedHashSet<>();
                        if (n.has("roles") && n.get("roles").isArray()) {
                            n.get("roles").forEach(r -> roles.add(r.asText()));
                        }
                        out.add(new KeyEntry(n.path("key").asText(""),
                                n.path("tenant_id").asText("default"),
                                n.path("user_id").asText("default"), roles));
                    }
                }
                return java.util.List.copyOf(out);
            } catch (Exception e) {
                throw new IllegalArgumentException("AUTH_API_KEYS 非法: " + e.getMessage(), e);
            }
        }

        private KeyEntry lookup(String key) {
            if (key == null || key.isBlank()) {
                return null;
            }
            KeyEntry matched = null;
            for (KeyEntry entry : entries) {
                if (java.security.MessageDigest.isEqual(
                        entry.key().getBytes(StandardCharsets.UTF_8),
                        key.getBytes(StandardCharsets.UTF_8))) {
                    matched = entry;
                }
            }
            return matched;
        }

        @Override
        public String authenticate(String userIdHeader, String sigHeader, String timestampHeader,
                                   String nonceHeader, Settings settings) {
            String key = sigHeader != null && !sigHeader.isBlank() ? sigHeader : userIdHeader;
            KeyEntry entry = lookup(key);
            if (entry == null) {
                throw new HttpError(401, ErrorCode.UNAUTHORIZED, "API Key 缺失或无效");
            }
            return entry.userId();
        }

        @Override
        public io.github.paopaonb666.agentbase.core.security.Identity resolve(
                String userIdHeader, String sigHeader, String timestampHeader,
                String nonceHeader, Settings settings) {
            String key = sigHeader != null && !sigHeader.isBlank() ? sigHeader : userIdHeader;
            KeyEntry entry = lookup(key);
            if (entry == null) {
                throw new HttpError(401, ErrorCode.UNAUTHORIZED, "API Key 缺失或无效");
            }
            return new io.github.paopaonb666.agentbase.core.security.Identity(
                    entry.tenantId(), entry.userId(), entry.roles(), java.util.Set.of(), "api_key");
        }
    }
}
