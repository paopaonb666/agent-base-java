package io.github.paopaonb666.agentbase.extensions.taskqueue;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.BuiltinExchangeType;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.extensions.logqueue.AmqpSupport;

/**
 * RabbitMQ 任务队列与事件总线（ADR-017，WP3）。
 *
 * <p>拓扑（全部持久化）：{@code agent-base.tasks}（direct，routing key =
 * task type）、{@code agent-base.events}（topic）、{@code agent-base.dlx}
 * （direct）；四个任务队列带 DLX；{@code dlq.<task_type>}；重试队列
 * {@code retry.<task_type>.<delay>s}（TTL + DLX 回主交换机）。
 *
 * <p>消息只带引用：payload 经 {@link #sanitizeTaskPayload} 清洗（丢弃敏感
 * 键、截断长字符串），JSON 字节上限 16KB。默认关闭（{@code TASK_QUEUE_ENABLED=false}）
 * 时本类不会被装配。
 */
public final class TaskQueue implements AutoCloseable {

    public static final List<String> TASK_TYPES =
            List.of("memory_capture", "ingest", "scheduler", "retention");
    public static final String RETRY_QUEUE_PREFIX = "retry.";
    public static final String DLQ_PREFIX = "dlq.";
    public static final double CONFIRM_TIMEOUT_SECONDS = 5.0;
    public static final int MAX_PAYLOAD_BYTES = 16 * 1024;
    public static final int MAX_STRING_CHARS = 1024;
    private static final List<String> SENSITIVE_KEY_PARTS = List.of(
            "password", "passwd", "secret", "token", "api_key", "apikey",
            "authorization", "cookie");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Settings.TaskQueueSettings settings;
    private final ConnectionFactory injectedFactory;
    private Connection connection;
    private Channel channel;
    private volatile String lastError;
    private final Map<String, Depth> depths = new LinkedHashMap<>();
    private final AtomicLong published = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();
    private final AtomicLong consumed = new AtomicLong();
    private final AtomicLong retried = new AtomicLong();
    private final AtomicLong deadLettered = new AtomicLong();

    public record Depth(int ready, int consumers) {}

    public TaskQueue(Settings.TaskQueueSettings settings) {
        this(settings, null);
    }

    TaskQueue(Settings.TaskQueueSettings settings, ConnectionFactory injectedFactory) {
        this.settings = settings;
        this.injectedFactory = injectedFactory;
    }

    public Settings.TaskQueueSettings settings() {
        return settings;
    }

    public boolean supports(String taskType) {
        return taskType != null && settings.taskTypes.contains(taskType);
    }

    public String health() {
        return lastError == null ? "ok" : "error";
    }

    public String lastError() {
        return lastError;
    }

    public long publishedCount() { return published.get(); }
    public long failureCount() { return failures.get(); }
    public long consumedCount() { return consumed.get(); }
    public long retriedCount() { return retried.get(); }
    public long deadLetteredCount() { return deadLettered.get(); }

    public static String taskQueueFor(Settings.TaskQueueSettings settings, String taskType) {
        return switch (taskType) {
            case "memory_capture" -> settings.captureQueue;
            case "ingest" -> settings.ingestQueue;
            case "scheduler" -> settings.schedulerQueue;
            case "retention" -> settings.retentionQueue;
            default -> throw new TaskQueueError("unknown task type '" + taskType + "'");
        };
    }

    public static String retryQueueName(String taskType, int delaySeconds) {
        return RETRY_QUEUE_PREFIX + taskType + "." + delaySeconds + "s";
    }

    public static String dlqName(String taskType) {
        return DLQ_PREFIX + taskType;
    }

    /** 清洗任务 payload（WP3 条目 130）：丢弃敏感键、截断长字符串。 */
    public static Object sanitizeTaskPayload(Object value) {
        return sanitizeTaskPayload(value, 0);
    }

    private static Object sanitizeTaskPayload(Object value, int depth) {
        if (depth > 8) {
            return null;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> cleaned = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                if (isSensitiveKey(key)) {
                    continue;
                }
                cleaned.put(key, sanitizeTaskPayload(entry.getValue(), depth + 1));
            }
            return cleaned;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>();
            for (int i = 0; i < Math.min(list.size(), 200); i++) {
                out.add(sanitizeTaskPayload(list.get(i), depth + 1));
            }
            return out;
        }
        if (value instanceof String text) {
            return text.length() > MAX_STRING_CHARS ? text.substring(0, MAX_STRING_CHARS) : text;
        }
        if (value == null || value instanceof Number || value instanceof Boolean) {
            return value;
        }
        String text = String.valueOf(value);
        return text.length() > MAX_STRING_CHARS ? text.substring(0, MAX_STRING_CHARS) : text;
    }

    private static boolean isSensitiveKey(String key) {
        String lowered = key.toLowerCase(Locale.ROOT);
        for (String part : SENSITIVE_KEY_PARTS) {
            if (lowered.contains(part)) {
                return true;
            }
        }
        return false;
    }

    /** 幂等声明任务/事件/DLX 拓扑（WP3 条目 50/55/56）。 */
    public static void declareTopology(Channel channel, Settings.TaskQueueSettings settings) throws IOException {
        channel.exchangeDeclare(settings.exchange, BuiltinExchangeType.DIRECT, true);
        channel.exchangeDeclare(settings.eventsExchange, BuiltinExchangeType.TOPIC, true);
        channel.exchangeDeclare(settings.deadLetterExchange, BuiltinExchangeType.DIRECT, true);
        for (String taskType : TASK_TYPES) {
            String queueName = taskQueueFor(settings, taskType);
            String deadLetter = dlqName(taskType);
            Map<String, Object> args = new LinkedHashMap<>();
            args.put("x-dead-letter-exchange", settings.deadLetterExchange);
            args.put("x-dead-letter-routing-key", deadLetter);
            channel.queueDeclare(queueName, true, false, false, args);
            channel.queueBind(queueName, settings.exchange, taskType);
            channel.queueDeclare(deadLetter, true, false, false, null);
            channel.queueBind(deadLetter, settings.deadLetterExchange, deadLetter);
            for (int delay : settings.retryDelaysSeconds) {
                Map<String, Object> retryArgs = new LinkedHashMap<>();
                retryArgs.put("x-message-ttl", delay * 1000);
                retryArgs.put("x-dead-letter-exchange", settings.exchange);
                retryArgs.put("x-dead-letter-routing-key", taskType);
                channel.queueDeclare(retryQueueName(taskType, delay), true, false, false, retryArgs);
            }
        }
    }

    public synchronized void connect() {
        closeLocked();
        Connection conn = null;
        Channel ch = null;
        try {
            ConnectionFactory factory = injectedFactory != null
                    ? injectedFactory : connectionFactory(settings);
            conn = factory.newConnection("agent-base-task-queue");
            ch = conn.createChannel();
            ch.confirmSelect();
            declareTopology(ch, settings);
            this.connection = conn;
            this.channel = ch;
            this.lastError = null;
        } catch (Exception e) {
            AmqpSupport.closeQuietly(ch);
            AmqpSupport.closeQuietly(conn);
            lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
            if (e instanceof RuntimeException re) {
                throw re;
            }
            throw new TaskQueueError("task-queue: connect failed", e);
        }
    }

    /** 发布任务消息；返回 message_id。失败抛 TaskQueueError。 */
    public synchronized String publish(String taskType, Map<String, Object> payload,
                                       Map<String, String> headers) {
        if (!TASK_TYPES.contains(taskType)) {
            throw new TaskQueueError("unknown task type '" + taskType + "'");
        }
        String messageId = UUID.randomUUID().toString().replace("-", "");
        Object clean = sanitizeTaskPayload(payload == null ? Map.of() : payload);
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("task_type", taskType);
        envelope.put("payload", clean instanceof Map<?, ?> ? clean : Map.of());
        envelope.put("message_id", messageId);
        envelope.put("created_at", System.currentTimeMillis() / 1000.0);
        String body;
        try {
            body = MAPPER.writeValueAsString(envelope);
        } catch (Exception e) {
            throw new TaskQueueError("task-queue: payload serialization failed", e);
        }
        if (body.getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD_BYTES) {
            throw new TaskQueueError("task payload too large (> " + MAX_PAYLOAD_BYTES + " bytes)");
        }
        Map<String, Object> merged = new LinkedHashMap<>();
        merged.put("task_type", taskType);
        merged.put("attempt", 0);
        merged.put("message_id", messageId);
        if (headers != null) {
            headers.forEach((k, v) -> {
                if (v != null && !v.isEmpty()) {
                    merged.put(k, v);
                }
            });
        }
        try {
            publishRaw(settings.exchange, taskType, body, messageId, merged);
            published.incrementAndGet();
            lastError = null;
            return messageId;
        } catch (RuntimeException e) {
            failures.incrementAndGet();
            lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
            throw new TaskQueueError("task-queue publish failed: " + lastError, e);
        }
    }

    /** 发布领域事件到 topic 交换机（WP3 条目 75）。 */
    public synchronized String publishEvent(String eventType, Map<String, Object> payload) {
        String messageId = UUID.randomUUID().toString().replace("-", "");
        Object clean = sanitizeTaskPayload(payload == null ? Map.of() : payload);
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("event_type", eventType);
        envelope.put("payload", clean instanceof Map<?, ?> ? clean : Map.of());
        envelope.put("event_id", messageId);
        envelope.put("created_at", System.currentTimeMillis() / 1000.0);
        String body;
        try {
            body = MAPPER.writeValueAsString(envelope);
        } catch (Exception e) {
            throw new TaskQueueError("task-queue: event serialization failed", e);
        }
        Map<String, Object> headers = new LinkedHashMap<>();
        headers.put("event_type", eventType);
        headers.put("message_id", messageId);
        try {
            publishRaw(settings.eventsExchange, eventType, body, messageId, headers);
            published.incrementAndGet();
            lastError = null;
            return messageId;
        } catch (RuntimeException e) {
            failures.incrementAndGet();
            lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
            throw new TaskQueueError("task-queue event publish failed: " + lastError, e);
        }
    }

    /** 发布原始消息（worker 重试队列/DLQ 复用）。 */
    public synchronized void publishRaw(String exchange, String routingKey, String body,
                                        String messageId, Map<String, Object> headers) {
        if (channel == null || connection == null || !connection.isOpen() || !channel.isOpen()) {
            connect();
        }
        AMQP.BasicProperties props = new AMQP.BasicProperties.Builder()
                .deliveryMode(2)
                .contentType("application/json")
                .appId("agent-base")
                .messageId(messageId)
                .timestamp(new Date())
                .headers(headers == null || headers.isEmpty() ? null : headers)
                .build();
        try {
            channel.basicPublish(exchange, routingKey, false, props,
                    body.getBytes(StandardCharsets.UTF_8));
            channel.waitForConfirmsOrDie((long) (CONFIRM_TIMEOUT_SECONDS * 1000));
        } catch (TimeoutException e) {
            closeLocked();
            throw new TaskQueueError("task-queue: no publisher confirm within "
                    + CONFIRM_TIMEOUT_SECONDS + " seconds", e);
        } catch (IOException e) {
            closeLocked();
            throw new TaskQueueError("task-queue: publish failed", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TaskQueueError("task-queue: publish interrupted", e);
        }
    }

    public synchronized Map<String, Depth> refreshDepths() {
        try {
            if (channel == null || connection == null || !connection.isOpen() || !channel.isOpen()) {
                connect();
            }
            Map<String, Depth> out = new LinkedHashMap<>();
            for (String taskType : TASK_TYPES) {
                String queue = taskQueueFor(settings, taskType);
                AMQP.Queue.DeclareOk ok = channel.queueDeclarePassive(queue);
                out.put(queue, new Depth(ok.getMessageCount(), ok.getConsumerCount()));
                String dlq = dlqName(taskType);
                AMQP.Queue.DeclareOk dlqOk = channel.queueDeclarePassive(dlq);
                out.put(dlq, new Depth(dlqOk.getMessageCount(), dlqOk.getConsumerCount()));
            }
            depths.clear();
            depths.putAll(out);
            lastError = null;
            return out;
        } catch (Exception e) {
            lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
            throw new TaskQueueError("task-queue depth query failed: " + lastError, e);
        }
    }

    public synchronized Map<String, Depth> depths() {
        return new LinkedHashMap<>(depths);
    }

    public synchronized void ping() {
        refreshDepths();
    }

    public String renderMetrics() {
        StringBuilder sb = new StringBuilder();
        sb.append("task_queue_published_total ").append(published.get()).append('\n');
        sb.append("task_queue_publish_failures_total ").append(failures.get()).append('\n');
        sb.append("task_queue_consumed_total ").append(consumed.get()).append('\n');
        sb.append("task_queue_retried_total ").append(retried.get()).append('\n');
        sb.append("task_queue_dead_lettered_total ").append(deadLettered.get()).append('\n');
        synchronized (this) {
            for (Map.Entry<String, Depth> e : depths.entrySet()) {
                sb.append("rabbitmq_queue_ready{queue=\"").append(e.getKey()).append("\"} ")
                        .append(e.getValue().ready()).append('\n');
                sb.append("rabbitmq_queue_consumers{queue=\"").append(e.getKey()).append("\"} ")
                        .append(e.getValue().consumers()).append('\n');
            }
        }
        return sb.toString();
    }

    void countConsumed() { consumed.incrementAndGet(); }
    void countRetried() { retried.incrementAndGet(); }
    void countDeadLettered() { deadLettered.incrementAndGet(); }

    @Override
    public synchronized void close() {
        closeLocked();
    }

    private void closeLocked() {
        Channel ch = channel;
        Connection conn = connection;
        channel = null;
        connection = null;
        AmqpSupport.closeQuietly(ch);
        AmqpSupport.closeQuietly(conn);
    }

    /** 由 TASK_QUEUE_URL 构造连接工厂（密码/vhost 覆盖已写入连接串）。 */
    public static ConnectionFactory connectionFactory(Settings.TaskQueueSettings settings) {
        ConnectionFactory factory = new ConnectionFactory();
        try {
            factory.setUri(buildConnectionUrl(settings));
        } catch (Exception e) {
            throw new TaskQueueError("task-queue: invalid connection URL", e);
        }
        factory.setConnectionTimeout((int) (AmqpSupport.CONNECT_TIMEOUT_SECONDS * 1000));
        factory.setHandshakeTimeout((int) (AmqpSupport.CONNECT_TIMEOUT_SECONDS * 1000));
        factory.setAutomaticRecoveryEnabled(false);
        factory.setTopologyRecoveryEnabled(false);
        factory.setThreadFactory(r -> {
            Thread t = new Thread(r, "task-queue-amqp");
            t.setDaemon(true);
            return t;
        });
        return factory;
    }

    /** 由 TASK_QUEUE_URL 构造连接串：password/vhost 非空时覆盖 URL 内嵌值。 */
    public static String buildConnectionUrl(Settings.TaskQueueSettings settings) {
        URI uri = URI.create(settings.url.value());
        String rawUserInfo = uri.getRawUserInfo();
        String username = "guest";
        String currentPassword = "";
        if (rawUserInfo != null) {
            int colon = rawUserInfo.indexOf(':');
            username = AmqpSupport.percentDecode(colon >= 0 ? rawUserInfo.substring(0, colon) : rawUserInfo);
            currentPassword = colon >= 0 ? AmqpSupport.percentDecode(rawUserInfo.substring(colon + 1)) : "";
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
            String userinfo = AmqpSupport.percentEncode(username);
            if (!effectivePassword.isEmpty()) {
                userinfo += ":" + AmqpSupport.percentEncode(effectivePassword);
            }
            netloc.insert(0, userinfo + "@");
        }
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        if (settings.vhost != null && !settings.vhost.isEmpty()) {
            path = "/" + AmqpSupport.percentEncode(settings.vhost);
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

    /** 连接目标 host:port（日志/报错用，绝不带凭据）。 */
    public static String endpoint(Settings.TaskQueueSettings settings) {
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

    /** 解析消息体（worker 用）：返回 task_type/payload/message_id。 */
    public static Map<String, Object> parseBody(String body) {
        try {
            return MAPPER.readValue(body, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            throw new TaskQueueError("task-queue: invalid message body", e);
        }
    }
}
