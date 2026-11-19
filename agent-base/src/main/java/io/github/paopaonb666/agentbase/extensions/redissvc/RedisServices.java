package io.github.paopaonb666.agentbase.extensions.redissvc;

import java.time.Duration;
import java.util.Locale;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.paopaonb666.agentbase.core.config.Settings;

/**
 * {@link RedisService} 装配工厂（对应 Python {@code RedisService.create}）。
 *
 * <p><b>启用即承诺</b>：{@code REDIS_ENABLED=true} 时建立连接并握手（ping），
 * 不可达即抛 {@link RedisService.RedisServiceError} 拒绝启动——绝不静默降级
 * 成"假共享"（多 worker 各自进程内记账比崩溃更危险）；{@code false} 返回
 * {@code null}（调用方全部回退进程内实现，与未移植前行为一致）。
 *
 * <p>Java 侧连接方案面：{@code redis://} 与 {@code rediss://}（TLS）经
 * Lettuce {@link RedisURI} 原生支持；{@code unix://}（Unix 域套接字）在
 * Windows 开发环境不可用，显式拒绝并指路（Python 侧 redis-py 同样需要
 * 本机套接字文件，这里只在配置期提前报错）。
 */
public final class RedisServices {

    private static final Logger LOG = LoggerFactory.getLogger(RedisServices.class);

    private RedisServices() {
    }

    /**
     * 按 {@code settings.redis} 装配。不可达抛
     * {@link RedisService.RedisServiceError}（启动 fail-fast）。
     */
    public static RedisService build(Settings settings) {
        Settings.RedisSettings rs = settings.redis;
        if (!rs.enabled) {
            return null;
        }
        String scheme = rs.url.contains("://")
                ? rs.url.split("://", 2)[0].toLowerCase(Locale.ROOT) : "";
        if ("unix".equals(scheme)) {
            throw new RedisService.RedisServiceError(
                    "REDIS_URL scheme 'unix://' is not supported by the Java rewrite; "
                            + "use redis:// or rediss://, or set REDIS_ENABLED=false");
        }
        // REDIS_PASSWORD 优先于 URL 内嵌密码（契约见 Settings.RedisSettings.password
        // 与 .env.example；审查 F-03：装配工厂此前漏读该字段，按文档配置独立密码
        // 的部署会以无凭据会话连接）。
        RedisURI uri = RedisURI.create(rs.url);
        String password = rs.password.value().strip();
        if (!password.isEmpty()) {
            uri.setPassword(password.toCharArray());
        }
        RedisClient client = RedisClient.create(uri);
        client.setDefaultTimeout(Duration.ofMillis(Math.round(rs.socketTimeoutSeconds * 1000)));
        try {
            StatefulRedisConnection<String, String> conn = client.connect();
            conn.sync().ping();
            LOG.info("redis: 治理状态外置已装配（{}，前缀 {}）",
                    Settings.maskUrlCredentials(rs.url), rs.keyPrefix);
            return new LettuceRedisService(client, conn, rs);
        } catch (Exception e) {
            try {
                client.shutdown();
            } catch (RuntimeException ignored) {
                // 握手失败的客户端释放（Python P2-4 的 Java 侧预防实现）。
            }
            // 异常消息打掩码后的 URL（审查 F-04：URL 内嵌密码不得进日志）。
            throw new RedisService.RedisServiceError(
                    "REDIS_ENABLED=true but Redis is unreachable at '%s' (%s: %s); "
                            + "set REDIS_ENABLED=false for single-process deployments "
                            + "or fix the connection".formatted(
                            Settings.maskUrlCredentials(rs.url),
                            e.getClass().getSimpleName(), e.getMessage()),
                    e);
        }
    }
}
