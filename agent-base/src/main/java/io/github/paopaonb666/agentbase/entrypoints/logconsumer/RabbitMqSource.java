package io.github.paopaonb666.agentbase.entrypoints.logconsumer;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.DefaultConsumer;
import com.rabbitmq.client.Envelope;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.extensions.logqueue.AmqpSupport;
import io.github.paopaonb666.agentbase.extensions.logqueue.LogQueueError;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * {@link MessageSource} 的 RabbitMQ Java 客户端适配器。
 *
 * <p>消费循环在调用线程里（{@code fetch} 阻塞等待本地队列）；投递回调只把
 * 消息放进本地队列，不做任何阻塞操作。关闭/重连时丢弃旧信道已投递但未
 * 处理的本地队列（旧 delivery_tag 在新信道无效）。
 */
public final class RabbitMqSource implements MessageSource {

    private final Settings.LogQueueSettings settings;
    private final int batchSize;
    private final ConnectionFactory injectedFactory;
    private final BlockingQueue<Message> deliveries = new LinkedBlockingQueue<>();
    private Connection connection;
    private Channel channel;

    public RabbitMqSource(Settings.LogQueueSettings settings, int batchSize) {
        this(settings, batchSize, null);
    }

    RabbitMqSource(Settings.LogQueueSettings settings, int batchSize, ConnectionFactory injectedFactory) {
        this.settings = settings;
        this.batchSize = batchSize;
        this.injectedFactory = injectedFactory;
    }

    /** 建连 → 声明与发布端相同的拓扑 → 设 prefetch → 开始消费；任一步失败都抛。 */
    @Override
    public synchronized void open() {
        close();
        Connection conn = null;
        Channel ch = null;
        try {
            ConnectionFactory factory = injectedFactory != null
                    ? injectedFactory : AmqpSupport.connectionFactory(settings);
            conn = factory.newConnection("agent-base-log-consumer");
            ch = conn.createChannel();
            AmqpSupport.declareTopology(ch, settings);
            ch.basicQos(batchSize);
            ch.basicConsume(settings.queue, false, new DefaultConsumer(ch) {
                @Override
                public void handleDelivery(String consumerTag, Envelope envelope,
                                           AMQP.BasicProperties properties, byte[] body) {
                    String text = new String(body == null ? new byte[0] : body, StandardCharsets.UTF_8);
                    String messageId = properties == null || properties.getMessageId() == null
                            ? "" : properties.getMessageId();
                    if (messageId.isEmpty()) {
                        messageId = sha256Hex(body == null ? new byte[0] : body);
                    }
                    deliveries.offer(new Message(envelope.getDeliveryTag(), text, messageId));
                }
            });
            this.connection = conn;
            this.channel = ch;
        } catch (Exception e) {
            AmqpSupport.closeQuietly(ch);
            AmqpSupport.closeQuietly(conn);
            if (e instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException("log-consumer: open failed", e);
        }
    }

    private static String sha256Hex(byte[] body) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(body);
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * 取一批：先等首条（至多 {@code timeoutSeconds}），再凑到批大小或超时。
     * 一条都没等到时顺带确认连接是否还活着——断了就抛，交给消费循环重连。
     */
    @Override
    public List<Message> fetch(double timeoutSeconds) throws Exception {
        long timeoutNanos = (long) (timeoutSeconds * 1_000_000_000L);
        long deadline = System.nanoTime() + timeoutNanos;
        Message first = deliveries.poll(timeoutNanos, TimeUnit.NANOSECONDS);
        if (first == null) {
            if (connection == null || channel == null || !connection.isOpen() || !channel.isOpen()) {
                throw new RuntimeException("log-consumer: connection to broker is closed");
            }
            return List.of();
        }
        List<Message> batch = new ArrayList<>();
        batch.add(first);
        while (batch.size() < batchSize) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                break;
            }
            Message next = deliveries.poll(remaining, TimeUnit.NANOSECONDS);
            if (next == null) {
                break;
            }
            batch.add(next);
        }
        return batch;
    }

    @Override
    public synchronized void ack(List<Message> messages) throws Exception {
        Channel ch = requireChannel();
        try {
            for (Message message : messages) {
                ch.basicAck(message.deliveryTag(), false);
            }
        } catch (IOException e) {
            throw new RuntimeException("log-consumer: ack failed", e);
        }
    }

    /** 整批重投（{@code requeue=true}）：只有写盘失败才走这里。 */
    @Override
    public synchronized void nack(List<Message> messages) throws Exception {
        Channel ch = requireChannel();
        try {
            for (Message message : messages) {
                ch.basicNack(message.deliveryTag(), false, true);
            }
        } catch (IOException e) {
            throw new RuntimeException("log-consumer: nack failed", e);
        }
    }

    private Channel requireChannel() {
        if (channel == null || connection == null || !connection.isOpen() || !channel.isOpen()) {
            throw new LogQueueError("log-consumer: source is not open");
        }
        return channel;
    }

    /** 幂等，不抛。未确认的消息随信道关闭由 broker 重投。 */
    @Override
    public synchronized void close() {
        Channel ch = channel;
        Connection conn = connection;
        channel = null;
        connection = null;
        deliveries.clear();
        AmqpSupport.closeQuietly(ch);
        AmqpSupport.closeQuietly(conn);
    }
}
