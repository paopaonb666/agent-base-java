package io.github.paopaonb666.agentbase.extensions.logqueue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import io.github.paopaonb666.agentbase.core.config.Settings;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeoutException;

/**
 * {@link LogQueuePublisher} 的 RabbitMQ Java 客户端适配器。
 *
 * <p>重试、凑批、截断都在 {@link LogQueueForwarder}；这里只做建连、
 * 幂等声明拓扑、逐条发布并等 publisher confirm、保活与队列深度查询。
 * 所有公开方法同步——RabbitMQ Channel 不是线程安全的，后台转发线程与
 * /metrics 深度查询必须串行访问。
 */
public final class RabbitMqPublisher implements LogQueuePublisher {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Settings.LogQueueSettings settings;
    private final ConnectionFactory injectedFactory;
    private Connection connection;
    private Channel channel;
    private final java.util.concurrent.atomic.AtomicLong returned =
            new java.util.concurrent.atomic.AtomicLong();
    private volatile String lastReturnReason = "";

    public RabbitMqPublisher(Settings.LogQueueSettings settings) {
        this(settings, null);
    }

    RabbitMqPublisher(Settings.LogQueueSettings settings, ConnectionFactory injectedFactory) {
        this.settings = settings;
        this.injectedFactory = injectedFactory;
    }

    @Override
    public synchronized void connect() {
        closeLocked();
        Connection conn = null;
        Channel ch = null;
        try {
            ConnectionFactory factory = injectedFactory != null
                    ? injectedFactory : AmqpSupport.connectionFactory(settings);
            conn = factory.newConnection("agent-base-log-queue");
            ch = conn.createChannel();
            ch.confirmSelect();
            ch.addReturnListener(returnMessage -> {
                returned.incrementAndGet();
                lastReturnReason = returnMessage.getReplyCode() + " " + returnMessage.getReplyText();
            });
            AmqpSupport.declareTopology(ch, settings);
            this.connection = conn;
            this.channel = ch;
        } catch (Exception e) {
            AmqpSupport.closeQuietly(ch);
            AmqpSupport.closeQuietly(conn);
            if (e instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException("log-queue: connect failed", e);
        }
    }

    @Override
    public synchronized void publish(List<String> messages) {
        if (channel == null || connection == null || !connection.isOpen() || !channel.isOpen()) {
            throw new LogQueueError("log-queue: publisher is not connected");
        }
        for (String line : messages) {
            Map<String, Object> headers = headersFor(line);
            AMQP.BasicProperties props = new AMQP.BasicProperties.Builder()
                    .deliveryMode(2)
                    .contentType("application/json")
                    .appId("agent-base")
                    .messageId(UUID.randomUUID().toString().replace("-", ""))
                    .timestamp(new Date())
                    .headers(headers.isEmpty() ? null : headers)
                    .build();
            try {
                long beforeReturned = returned.get();
                channel.basicPublish(settings.exchange, AmqpSupport.ROUTING_KEY, true, props,
                        line.getBytes(StandardCharsets.UTF_8));
                channel.waitForConfirmsOrDie((long) (AmqpSupport.CONFIRM_TIMEOUT_SECONDS * 1000));
                if (returned.get() > beforeReturned) {
                    throw new LogQueueError("log-queue: message returned by broker (" + lastReturnReason + ")");
                }
            } catch (TimeoutException e) {
                throw new RuntimeException("log-queue: no publisher confirm within "
                        + AmqpSupport.CONFIRM_TIMEOUT_SECONDS + " seconds", e);
            } catch (IOException e) {
                String message = e.getMessage() == null ? "" : e.getMessage();
                if (message.toLowerCase(java.util.Locale.ROOT).contains("nack")) {
                    throw new RuntimeException("log-queue: broker nacked the publish", e);
                }
                throw new RuntimeException("log-queue: publish failed", e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("log-queue: publish interrupted", e);
            }
        }
    }

    private static Map<String, Object> headersFor(String line) {
        Map<String, Object> headers = new LinkedHashMap<>();
        try {
            JsonNode payload = MAPPER.readTree(line);
            if (payload != null && payload.isObject()) {
                JsonNode rid = payload.get("request_id");
                if (rid != null && rid.isTextual() && !rid.asText().isEmpty()
                        && !"-".equals(rid.asText())) {
                    headers.put("request_id", rid.asText());
                }
                JsonNode trace = payload.get("trace_id");
                if (trace != null && trace.isTextual() && !trace.asText().isEmpty()) {
                    headers.put("trace_id", trace.asText());
                }
            }
        } catch (Exception ignored) {
            // 非 JSON 行照常发布，只是没有 headers。
        }
        return headers;
    }

    @Override
    public synchronized void keepalive() {
        if (connection == null || channel == null || !connection.isOpen() || !channel.isOpen()) {
            throw new RuntimeException("log-queue: connection to broker is closed");
        }
    }

    @Override
    public synchronized Integer queueDepth() {
        if (channel == null || connection == null || !connection.isOpen() || !channel.isOpen()) {
            throw new LogQueueError("log-queue: publisher is not connected");
        }
        try {
            AMQP.Queue.DeclareOk ok = channel.queueDeclarePassive(settings.queue);
            return ok.getMessageCount();
        } catch (IOException e) {
            throw new RuntimeException("log-queue: queue depth query failed", e);
        }
    }

    @Override
    public synchronized void deadLetter(List<String> messages, String reason) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        if (channel == null || connection == null || !connection.isOpen() || !channel.isOpen()) {
            throw new LogQueueError("log-queue: publisher is not connected");
        }
        for (String line : messages) {
            Map<String, Object> headers = headersFor(line);
            headers.put("x-dead-letter-reason", reason == null ? "" : reason);
            AMQP.BasicProperties props = new AMQP.BasicProperties.Builder()
                    .deliveryMode(2)
                    .contentType("application/json")
                    .appId("agent-base")
                    .messageId(UUID.randomUUID().toString().replace("-", ""))
                    .timestamp(new Date())
                    .headers(headers)
                    .build();
            try {
                channel.basicPublish(settings.exchange, AmqpSupport.ROUTING_KEY + ".dlq", false, props,
                        line.getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new RuntimeException("log-queue: dead-letter publish failed", e);
            }
        }
        try {
            channel.waitForConfirmsOrDie((long) (AmqpSupport.CONFIRM_TIMEOUT_SECONDS * 1000));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("log-queue: dead-letter publish interrupted", e);
        } catch (Exception e) {
            throw new RuntimeException("log-queue: dead-letter confirm failed", e);
        }
    }

    /** broker 退回计数（mandatory 不可路由）。 */
    public long returnedCount() {
        return returned.get();
    }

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

    /** 由 LOG_QUEUE_URL 构造连接串（测试/诊断用）。 */
    public static String buildConnectionUrl(Settings.LogQueueSettings settings) {
        return AmqpSupport.buildConnectionUrl(settings);
    }
}
