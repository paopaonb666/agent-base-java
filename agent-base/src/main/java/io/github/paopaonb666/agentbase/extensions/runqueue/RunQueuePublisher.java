package io.github.paopaonb666.agentbase.extensions.runqueue;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.BuiltinExchangeType;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.run.RunOutboxEvent;
import io.github.paopaonb666.agentbase.core.run.RunOutboxRelay;
import io.github.paopaonb666.agentbase.extensions.logqueue.AmqpSupport;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.Objects;
import java.util.concurrent.TimeoutException;

/**
 * Run 队列 AMQP 发布器（W3 v3 §5.2）：独立交换机 {@code agent-base.runs}
 * （direct）+ 队列 {@code RUN_QUEUE_NAME}，routing key {@code run.execute}；
 * 持久化消息 + publisher confirm（5s 超时），message_id = outbox.event_id。
 */
public final class RunQueuePublisher implements RunOutboxRelay.Publisher, AutoCloseable {

    public static final String EXCHANGE = "agent-base.runs";
    public static final String ROUTING_KEY = "run.execute";
    public static final double CONFIRM_TIMEOUT_SECONDS = 5.0;

    private final Settings.RunSettings settings;
    private final ConnectionFactory injectedFactory;
    private Connection connection;
    private Channel channel;

    public RunQueuePublisher(Settings.RunSettings settings) {
        this(settings, null);
    }

    public RunQueuePublisher(Settings.RunSettings settings, ConnectionFactory injectedFactory) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.injectedFactory = injectedFactory;
    }

    public static void declareTopology(Channel channel, String queueName) throws java.io.IOException {
        channel.exchangeDeclare(EXCHANGE, BuiltinExchangeType.DIRECT, true);
        channel.queueDeclare(queueName, true, false, false, null);
        channel.queueBind(queueName, EXCHANGE, ROUTING_KEY);
    }

    public static ConnectionFactory connectionFactory(Settings.RunSettings settings) {
        ConnectionFactory factory = new ConnectionFactory();
        try {
            factory.setUri(settings.queueUrl.value());
        } catch (Exception e) {
            throw new IllegalStateException("run-queue: invalid RUN_QUEUE_URL", e);
        }
        factory.setConnectionTimeout((int) (AmqpSupport.CONNECT_TIMEOUT_SECONDS * 1000));
        factory.setHandshakeTimeout((int) (AmqpSupport.CONNECT_TIMEOUT_SECONDS * 1000));
        factory.setAutomaticRecoveryEnabled(false);
        factory.setTopologyRecoveryEnabled(false);
        factory.setThreadFactory(r -> {
            Thread t = new Thread(r, "run-queue-amqp");
            t.setDaemon(true);
            return t;
        });
        return factory;
    }

    private synchronized void ensureConnected() throws Exception {
        if (connection != null && connection.isOpen() && channel != null && channel.isOpen()) {
            return;
        }
        closeLocked();
        ConnectionFactory factory = injectedFactory != null
                ? injectedFactory : connectionFactory(settings);
        Connection conn = factory.newConnection("agent-base-run-relay");
        Channel ch = conn.createChannel();
        ch.confirmSelect();
        declareTopology(ch, settings.queueName);
        this.connection = conn;
        this.channel = ch;
    }

    @Override
    public synchronized void publish(RunOutboxEvent event) throws Exception {
        Objects.requireNonNull(event, "event");
        ensureConnected();
        AMQP.BasicProperties props = new AMQP.BasicProperties.Builder()
                .deliveryMode(2)
                .contentType("application/json")
                .appId("agent-base")
                .messageId(event.eventId())
                .timestamp(new Date())
                .headers(java.util.Map.of("event_type", event.eventType()))
                .build();
        try {
            channel.basicPublish(EXCHANGE, ROUTING_KEY, false, props,
                    event.payloadJson().getBytes(StandardCharsets.UTF_8));
            channel.waitForConfirmsOrDie((long) (CONFIRM_TIMEOUT_SECONDS * 1000));
        } catch (TimeoutException | java.io.IOException e) {
            closeLocked();
            throw e;
        }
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
}
