package io.github.paopaonb666.agentbase.extensions.runqueue;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.DefaultConsumer;
import com.rabbitmq.client.Envelope;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.run.RunHealth;
import io.github.paopaonb666.agentbase.extensions.logqueue.AmqpSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Run 队列消费者（W3 v3 §5.2）：自有 AMQP channel、basicQos=并发数、手动 ack；
 * 不写 task_idempotency、不设 TTL 重试队列/DLQ 丢弃。消息只是唤醒提示：
 * handler 内 claim 失败（已处理/已终态/被重排）同样 ack。
 */
public final class RunQueueConsumer implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(RunQueueConsumer.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @FunctionalInterface
    public interface Handler {
        void handle(String runId) throws Exception;
    }

    private final Settings.RunSettings settings;
    private final Handler handler;
    private final ConnectionFactory injectedFactory;
    private final ExecutorService executor;
    private Connection connection;
    private Channel channel;
    private String consumerTag;
    private volatile boolean running;
    private boolean reconnecting;
    private Thread reconnectThread;

    public RunQueueConsumer(Settings.RunSettings settings, Handler handler) {
        this(settings, handler, null);
    }

    public RunQueueConsumer(Settings.RunSettings settings, Handler handler,
                            ConnectionFactory injectedFactory) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.handler = Objects.requireNonNull(handler, "handler");
        this.injectedFactory = injectedFactory;
        int concurrency = Math.max(1, settings.workerConcurrency);
        this.executor = Executors.newFixedThreadPool(concurrency, r -> {
            Thread t = new Thread(r, "run-consumer-exec");
            t.setDaemon(true);
            return t;
        });
    }

    public boolean isRunning() {
        return running;
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        try {
            open();
            RunHealth.recordConsumerActivity();
            LOG.info("run-consumer: 已启动，队列={}，并发={}", settings.queueName,
                    settings.workerConcurrency);
        } catch (Exception e) {
            running = false;
            if (e instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException("run-consumer: start failed", e);
        }
    }

    private void open() throws Exception {
        Connection conn = null;
        Channel ch = null;
        try {
            ConnectionFactory factory = injectedFactory != null
                    ? injectedFactory : RunQueuePublisher.connectionFactory(settings);
            conn = factory.newConnection("agent-base-run-worker");
            ch = conn.createChannel();
            ch.basicQos(Math.max(1, settings.workerConcurrency));
            RunQueuePublisher.declareTopology(ch, settings.queueName);
            Channel consumeChannel = ch;
            String tag = ch.basicConsume(settings.queueName, false, new DefaultConsumer(ch) {
                @Override
                public void handleDelivery(String tag, Envelope envelope,
                                           AMQP.BasicProperties properties, byte[] body) {
                    submit(consumeChannel, envelope, body);
                }
            });
            Connection watched = conn;
            this.connection = conn;
            this.channel = ch;
            this.consumerTag = tag;
            watched.addShutdownListener(cause -> onConnectionShutdown(watched));
        } catch (Exception e) {
            AmqpSupport.closeQuietly(ch);
            AmqpSupport.closeQuietly(conn);
            throw e;
        }
    }

    private void onConnectionShutdown(Connection closed) {
        synchronized (this) {
            if (!running || connection != closed || reconnecting) {
                return;
            }
            reconnecting = true;
            reconnectThread = new Thread(this::reconnectLoop, "run-consumer-reconnect");
            reconnectThread.setDaemon(true);
            reconnectThread.start();
        }
    }

    private void reconnectLoop() {
        long delay = 1000L;
        try {
            while (true) {
                synchronized (this) {
                    if (!running) {
                        return;
                    }
                }
                sleepQuietly(delay);
                synchronized (this) {
                    if (!running) {
                        return;
                    }
                    try {
                        closeLocked();
                        open();
                        RunHealth.recordConsumerActivity();
                        LOG.info("run-consumer: 已重连，队列={}", settings.queueName);
                        return;
                    } catch (Exception e) {
                        LOG.warn("run-consumer: 重连失败，{}ms 后重试：{}", delay, e.toString());
                        closeLocked();
                    }
                }
                delay = Math.min(delay * 2, 15_000L);
            }
        } finally {
            synchronized (this) {
                reconnecting = false;
                reconnectThread = null;
            }
        }
    }

    private void closeLocked() {
        Channel ch = channel;
        Connection conn = connection;
        channel = null;
        connection = null;
        consumerTag = null;
        AmqpSupport.closeQuietly(ch);
        AmqpSupport.closeQuietly(conn);
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void submit(Channel ch, Envelope envelope, byte[] body) {
        if (!running) {
            return;
        }
        String text = new String(body, StandardCharsets.UTF_8);
        executor.submit(() -> processDelivery(ch, envelope.getDeliveryTag(), text));
    }

    void processDelivery(Channel ch, long deliveryTag, String body) {
        boolean ok = false;
        try {
            String runId = parseRunId(body);
            if (runId != null && !runId.isEmpty()) {
                handler.handle(runId);
            } else {
                LOG.warn("run-consumer: 消息缺少 run_id，直接 ack：{}", body);
            }
            ok = true;
        } catch (Throwable e) {
            LOG.warn("run-consumer: 处理投递失败（仍 ack，重排由租约/reaper 兜底）：{}", e.toString());
        } finally {
            try {
                if (ch != null && ch.isOpen()) {
                    ch.basicAck(deliveryTag, false);
                }
            } catch (IOException e) {
                LOG.warn("run-consumer: ack 失败：{}", e.toString());
            }
            RunHealth.recordConsumerDelivery(ok);
        }
    }

    static String parseRunId(String body) {
        try {
            Map<String, Object> parsed = MAPPER.readValue(body, new TypeReference<Map<String, Object>>() {});
            Object runId = parsed.get("run_id");
            return runId == null ? null : String.valueOf(runId);
        } catch (Exception e) {
            return null;
        }
    }

    /** 停止接收新投递（SIGTERM drain 第一步）：保留在途 handler，不再把新消息 ack 掉。 */
    public synchronized void stopConsuming() {
        running = false;
        Thread rt = reconnectThread;
        if (rt != null) {
            rt.interrupt();
        }
        try {
            if (channel != null && channel.isOpen() && consumerTag != null) {
                channel.basicCancel(consumerTag);
            }
        } catch (Exception e) {
            LOG.debug("run-consumer: basicCancel 失败：{}", e.toString());
        }
    }

    @Override
    public synchronized void close() {
        stopConsuming();
        executor.shutdown();
        try {
            if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        }
        Thread rt = reconnectThread;
        if (rt != null && rt != Thread.currentThread()) {
            try {
                rt.join(1000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        closeLocked();
    }
}
