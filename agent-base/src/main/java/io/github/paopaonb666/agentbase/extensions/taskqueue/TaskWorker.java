package io.github.paopaonb666.agentbase.extensions.taskqueue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.DefaultConsumer;
import com.rabbitmq.client.Envelope;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.storage.CoreStore;
import io.github.paopaonb666.agentbase.extensions.logqueue.AmqpSupport;

/**
 * 任务队列消费者（WP3）：手动 ack、消费幂等、单任务超时、TTL 重试、
 * 死信与优雅停机。
 *
 * <p>消费前用 {@code task_idempotency} 占位（message_id 为幂等键）；已处理
 * 直接 ack 跳过。成功写 done；失败释放占位并按 attempt 投递到重试队列
 * （{@code retry.<task_type>.<delay>s}，TTL 到期 DLX 回主交换机）；超过
 * {@code max_attempts} 或未知任务类型 nack 不重投（进 DLQ）。
 */
public final class TaskWorker implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(TaskWorker.class);

    private final Settings.TaskQueueSettings settings;
    private final TaskQueue queue;
    private final CoreStore idempotencyStore;
    private final Map<String, TaskHandler> handlers;
    private final List<String> queues;
    private final ExecutorService executor;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile Connection connection;
    private volatile Channel channel;
    private final List<String> consumerTags = new ArrayList<>();
    private volatile int remainingOnce = -1;

    public TaskWorker(Settings.TaskQueueSettings settings, TaskQueue queue,
                      CoreStore idempotencyStore, Map<String, TaskHandler> handlers) {
        this(settings, queue, idempotencyStore, handlers, null);
    }

    public TaskWorker(Settings.TaskQueueSettings settings, TaskQueue queue,
                      CoreStore idempotencyStore, Map<String, TaskHandler> handlers,
                      List<String> queues) {
        this.settings = settings;
        this.queue = queue;
        this.idempotencyStore = idempotencyStore;
        this.handlers = new LinkedHashMap<>(handlers == null ? Map.of() : handlers);
        this.queues = queues == null || queues.isEmpty()
                ? defaultQueues(settings) : List.copyOf(queues);
        this.executor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "task-worker-exec");
            t.setDaemon(true);
            return t;
        });
    }

    private static List<String> defaultQueues(Settings.TaskQueueSettings settings) {
        List<String> out = new ArrayList<>();
        for (String taskType : TaskQueue.TASK_TYPES) {
            if (settings.taskTypes.contains(taskType)) {
                out.add(TaskQueue.taskQueueFor(settings, taskType));
            }
        }
        return out;
    }

    public boolean isRunning() {
        return running.get();
    }

    /** 启动消费（阻塞式建连；失败抛 TaskQueueError）。 */
    public synchronized void start() {
        if (running.get()) {
            return;
        }
        Connection conn = null;
        Channel ch = null;
        try {
            conn = TaskQueue.connectionFactory(settings).newConnection("agent-base-task-worker");
            ch = conn.createChannel();
            ch.basicQos(settings.prefetchCount);
            TaskQueue.declareTopology(ch, settings);
            for (String queueName : queues) {
                String tag = ch.basicConsume(queueName, false, new DefaultConsumer(ch) {
                    @Override
                    public void handleDelivery(String consumerTag, Envelope envelope,
                                               AMQP.BasicProperties properties, byte[] body) {
                        handleDelivery(queueName, envelope, properties, body);
                    }
                });
                consumerTags.add(tag);
            }
            this.connection = conn;
            this.channel = ch;
            running.set(true);
            LOG.info("task-worker: 已启动，消费队列 {}", queues);
        } catch (Exception e) {
            AmqpSupport.closeQuietly(ch);
            AmqpSupport.closeQuietly(conn);
            if (e instanceof RuntimeException re) {
                throw re;
            }
            throw new TaskQueueError("task-worker: start failed", e);
        }
    }

    /** 只消费至多 N 条后停止（--once 语义；测试用）。 */
    public void setOnceLimit(int limit) {
        this.remainingOnce = limit;
    }

    private void handleDelivery(String queueName, Envelope envelope,
                                AMQP.BasicProperties properties, byte[] bodyBytes) {
        Channel ch = channel;
        if (ch == null) {
            return;
        }
        long tag = envelope.getDeliveryTag();
        String body = new String(bodyBytes, StandardCharsets.UTF_8);
        String messageId = properties == null ? "" : (properties.getMessageId() == null ? "" : properties.getMessageId());
        Map<String, Object> headers = properties == null || properties.getHeaders() == null
                ? Map.of() : properties.getHeaders();
        String taskType = "";
        Map<String, Object> payload = Map.of();
        try {
            Map<String, Object> parsed = TaskQueue.parseBody(body);
            taskType = String.valueOf(parsed.getOrDefault("task_type", ""));
            Object rawPayload = parsed.get("payload");
            if (rawPayload instanceof Map<?, ?> map) {
                Map<String, Object> copy = new LinkedHashMap<>();
                map.forEach((k, v) -> copy.put(String.valueOf(k), v));
                payload = copy;
            }
            if (messageId.isEmpty()) {
                messageId = String.valueOf(parsed.getOrDefault("message_id", ""));
            }
        } catch (RuntimeException e) {
            LOG.warn("task-worker: 消息体非法，进 DLQ（queue={}）", queueName);
            nack(ch, tag, false);
            return;
        }
        int attempt = intHeader(headers.get("attempt"), 0);
        TaskMessage message = new TaskMessage(tag, taskType, payload, messageId, headers, attempt, body);
        TaskHandler handler = handlers.get(taskType);
        if (handler == null) {
            LOG.warn("task-worker: 未知任务类型 '{}'，进 DLQ", taskType);
            queue.countDeadLettered();
            nack(ch, tag, false);
            finishOnce();
            return;
        }
        if (idempotencyStore != null && !messageId.isEmpty()) {
            try {
                if (!idempotencyStore.claimTaskIdempotency(messageId)) {
                    LOG.debug("task-worker: 重复消息 {}，跳过", messageId);
                    ack(ch, tag);
                    finishOnce();
                    return;
                }
            } catch (RuntimeException e) {
                LOG.warn("task-worker: 幂等占位失败（继续执行，至少一次语义）", e);
            }
        }
        boolean ok = false;
        Throwable failure = null;
        Future<?> future = executor.submit(() -> {
            try {
                handler.handle(message);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        try {
            future.get((long) (settings.taskTimeoutSeconds * 1000.0), TimeUnit.MILLISECONDS);
            ok = true;
        } catch (TimeoutException e) {
            future.cancel(true);
            failure = new TaskQueueError("task timeout after " + settings.taskTimeoutSeconds + "s");
        } catch (Exception e) {
            failure = e.getCause() == null ? e : e.getCause();
        }
        if (ok) {
            if (idempotencyStore != null && !messageId.isEmpty()) {
                try {
                    idempotencyStore.completeTaskIdempotency(messageId, "done", "");
                } catch (RuntimeException ignored) {
                    // 幂等写回失败不改变已成功的任务结果。
                }
            }
            queue.countConsumed();
            ack(ch, tag);
            finishOnce();
            return;
        }
        if (idempotencyStore != null && !messageId.isEmpty()) {
            try {
                idempotencyStore.releaseTaskIdempotency(messageId);
            } catch (RuntimeException ignored) {
                // 释放失败由 TTL/重试兜底。
            }
        }
        LOG.warn("task-worker: 任务 {}（{}）失败：{}", taskType, messageId,
                failure == null ? "unknown" : failure.toString());
        int nextAttempt = attempt + 1;
        if (nextAttempt < settings.maxAttempts) {
            int delay = settings.retryDelaysSeconds.get(
                    Math.min(nextAttempt - 1, settings.retryDelaysSeconds.size() - 1));
            String retryQueue = TaskQueue.retryQueueName(taskType, delay);
            Map<String, Object> retryHeaders = new LinkedHashMap<>(headers);
            retryHeaders.put("attempt", nextAttempt);
            retryHeaders.put("task_type", taskType);
            retryHeaders.put("message_id", messageId);
            try {
                queue.publishRaw("", retryQueue, body, messageId, retryHeaders);
                queue.countRetried();
                ack(ch, tag);
            } catch (RuntimeException e) {
                LOG.warn("task-worker: 重试投递失败，requeue 原消息", e);
                nack(ch, tag, true);
            }
        } else {
            queue.countDeadLettered();
            nack(ch, tag, false);
        }
        finishOnce();
    }

    private void finishOnce() {
        if (remainingOnce > 0) {
            remainingOnce--;
            if (remainingOnce == 0) {
                stop();
            }
        }
    }

    private static int intHeader(Object value, int fallback) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static void ack(Channel ch, long tag) {
        try {
            ch.basicAck(tag, false);
        } catch (IOException e) {
            LOG.warn("task-worker: ack 失败（broker 重投）", e);
        }
    }

    private static void nack(Channel ch, long tag, boolean requeue) {
        try {
            ch.basicNack(tag, false, requeue);
        } catch (IOException e) {
            LOG.warn("task-worker: nack 失败", e);
        }
    }

    /** 优雅停机：取消消费、等待在途任务（有界）、关闭连接。 */
    public synchronized void stop() {
        if (!running.getAndSet(false)) {
            return;
        }
        Channel ch = channel;
        if (ch != null) {
            for (String tag : consumerTags) {
                try {
                    ch.basicCancel(tag);
                } catch (Exception ignored) {
                    // 取消是尽力而为。
                }
            }
        }
        consumerTags.clear();
        executor.shutdown();
        try {
            executor.awaitTermination((long) (settings.taskTimeoutSeconds * 1000.0),
                    TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        executor.shutdownNow();
        AmqpSupport.closeQuietly(ch);
        AmqpSupport.closeQuietly(connection);
        channel = null;
        connection = null;
    }

    @Override
    public void close() {
        stop();
    }
}
