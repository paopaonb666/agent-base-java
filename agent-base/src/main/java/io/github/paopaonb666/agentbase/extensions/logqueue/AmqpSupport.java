package io.github.paopaonb666.agentbase.extensions.logqueue;

import com.rabbitmq.client.BuiltinExchangeType;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import io.github.paopaonb666.agentbase.core.config.Settings;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * RabbitMQ 公共连接/拓扑辅助（ADR-015）：日志外送与日志消费共用同一套
 * 连接参数、拓扑声明与 URL 构造；不持有连接状态。
 */
public final class AmqpSupport {

    private AmqpSupport() {}

    /** routing key：交换机 agent-base.logs --app--> 队列 agent-base.logs.app。 */
    public static final String ROUTING_KEY = "app";
    /** 建连（TCP + AMQP 握手）等待上限（秒）。 */
    public static final double CONNECT_TIMEOUT_SECONDS = 10.0;
    /** 关闭信道 / 连接的等待上限（秒）。 */
    public static final double CLOSE_TIMEOUT_SECONDS = 3.0;
    /** 单条消息等待 publisher confirm 的上限（秒）。 */
    public static final double CONFIRM_TIMEOUT_SECONDS = 5.0;

    /** 由配置构造 RabbitMQ 连接工厂（密码/vhost 覆盖已写入连接串）。 */
    public static ConnectionFactory connectionFactory(Settings.LogQueueSettings settings) {
        ConnectionFactory factory = new ConnectionFactory();
        try {
            factory.setUri(buildConnectionUrl(settings));
        } catch (Exception e) {
            throw new LogQueueError("log-queue: invalid connection URL", e);
        }
        factory.setConnectionTimeout((int) (CONNECT_TIMEOUT_SECONDS * 1000));
        factory.setHandshakeTimeout((int) (CONNECT_TIMEOUT_SECONDS * 1000));
        factory.setAutomaticRecoveryEnabled(false);
        factory.setTopologyRecoveryEnabled(false);
        factory.setThreadFactory(r -> {
            Thread t = new Thread(r, "log-queue-amqp");
            t.setDaemon(true);
            return t;
        });
        return factory;
    }

    /** 幂等声明交换机 / 队列 / 绑定（均持久化）。 */
    public static void declareTopology(Channel channel, Settings.LogQueueSettings settings) throws IOException {
        channel.exchangeDeclare(settings.exchange, BuiltinExchangeType.DIRECT, true);
        channel.queueDeclare(settings.queue, true, false, false, null);
        channel.queueBind(settings.queue, settings.exchange, ROUTING_KEY);
        // 重试队列：消息 TTL 到期经 DLX 回到主交换机；死信队列承接永久失败批次。
        java.util.Map<String, Object> retryArgs = new java.util.HashMap<>();
        retryArgs.put("x-message-ttl", 30_000);
        retryArgs.put("x-dead-letter-exchange", settings.exchange);
        retryArgs.put("x-dead-letter-routing-key", ROUTING_KEY);
        channel.queueDeclare(settings.queue + ".retry", true, false, false, retryArgs);
        channel.queueBind(settings.queue + ".retry", settings.exchange, ROUTING_KEY + ".retry");
        channel.queueDeclare(settings.queue + ".dlq", true, false, false, null);
        channel.queueBind(settings.queue + ".dlq", settings.exchange, ROUTING_KEY + ".dlq");
    }

    /**
     * 由 LOG_QUEUE_URL 构造连接串：password 非空时覆盖 URL 内嵌密码，
     * vhost 非空时覆盖 URL 内嵌 vhost（多环境隔离）。用户名、主机、端口、
     * 查询参数原样保留；密码与 vhost 按 URL 规则转义。
     */
    public static String buildConnectionUrl(Settings.LogQueueSettings settings) {
        URI uri = URI.create(settings.url.value());
        String rawUserInfo = uri.getRawUserInfo();
        String username = "guest";
        String currentPassword = "";
        if (rawUserInfo != null) {
            int colon = rawUserInfo.indexOf(':');
            username = percentDecode(colon >= 0 ? rawUserInfo.substring(0, colon) : rawUserInfo);
            currentPassword = colon >= 0 ? percentDecode(rawUserInfo.substring(colon + 1)) : "";
        }
        String override = settings.password.value();
        String effectivePassword = override != null && !override.isEmpty() ? override : currentPassword;
        String host = uri.getHost() == null ? "" : uri.getHost();
        if (host.contains(":") && !host.startsWith("[")) {
            host = "[" + host + "]";
        }
        StringBuilder netloc = new StringBuilder(host);
        if (uri.getPort() != -1) {
            netloc.append(':').append(uri.getPort());
        }
        if (rawUserInfo != null || (override != null && !override.isEmpty())) {
            String userinfo = percentEncode(username);
            if (!effectivePassword.isEmpty()) {
                userinfo += ":" + percentEncode(effectivePassword);
            }
            netloc.insert(0, userinfo + "@");
        }
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        if (settings.vhost != null && !settings.vhost.isEmpty()) {
            path = "/" + percentEncode(settings.vhost);
        }
        StringBuilder out = new StringBuilder();
        out.append(uri.getScheme()).append("://").append(netloc).append(path);
        if (uri.getRawQuery() != null) {
            out.append('?').append(uri.getRawQuery());
        }
        if (uri.getRawFragment() != null) {
            out.append('#').append(uri.getRawFragment());
        }
        return out.toString();
    }

    /** 连接目标的 host:port（供日志与报错使用）——绝不带 URL 里的凭据。 */
    public static String endpoint(Settings.LogQueueSettings settings) {
        try {
            URI uri = URI.create(settings.url.value());
            String host = uri.getHost();
            if (host == null || host.isEmpty()) {
                return "unknown";
            }
            int port = uri.getPort();
            if (port <= 0) {
                port = "amqps".equalsIgnoreCase(uri.getScheme()) ? 5671 : 5672;
            }
            return host + ":" + port;
        } catch (RuntimeException e) {
            return "unknown";
        }
    }

    public static String percentEncode(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '.' || c == '_' || c == '~') {
                out.append((char) c);
            } else {
                out.append('%').append(String.format(Locale.ROOT, "%02X", c));
            }
        }
        return out.toString();
    }

    public static String percentDecode(String value) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '%' && i + 2 < value.length()) {
                int hi = Character.digit(value.charAt(i + 1), 16);
                int lo = Character.digit(value.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    bytes.write((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            byte[] raw = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
            bytes.write(raw, 0, raw.length);
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    public static void closeQuietly(Channel channel) {
        if (channel == null) {
            return;
        }
        try {
            channel.close();
        } catch (Exception ignored) {
            // 关闭是尽力而为。
        }
    }

    public static void closeQuietly(Connection connection) {
        if (connection == null) {
            return;
        }
        try {
            connection.close();
        } catch (Exception ignored) {
            // 关闭是尽力而为。
        }
    }
}
