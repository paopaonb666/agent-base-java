package io.github.paopaonb666.agentbase.extensions.logqueue;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import io.github.paopaonb666.agentbase.core.config.Settings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * 有界队列 + 后台发布线程（ADR-015）。
 *
 * <p>数据路径：logger → {@link LogQueueAppender}（补 request_id、序列化、
 * 非阻塞入队）→ 后台线程 {@code log-queue}（凑批、发布、等 publisher
 * confirm；失败保留这批、退避重连）。队列满即计数丢弃；告警限频且由
 * {@code agent_base.logqueue} logger 发出（appender 跳过自身记录）。
 *
 * <p>连不上不阻塞启动：后台线程自动重连，{@code /health} 报 {@code error}
 * 让它可见，但不决定服务能否提供服务。
 */
public final class LogQueueForwarder implements AutoCloseable {

    /** 处理器名与本模块 logger 名相同：appender 据此跳过自身记录。 */
    public static final String HANDLER_NAME = "agent_base.logqueue";
    public static final double BACKOFF_START_SECONDS = 1.0;
    /** 排空期睡眠的时钟量化余量（秒），对齐 Python perf B0 修复。 */
    public static final double CLOCK_GRID_SECONDS = 2 * 15.625 / 1000.0;
    /** 告警限频间隔（秒）：broker 不可达期间每 30 秒最多一条告警。 */
    public static final double WARN_INTERVAL_SECONDS = 30.0;

    private static final Logger LOG = LoggerFactory.getLogger(HANDLER_NAME);

    /** 可注入的睡眠（测试用）；默认实现走 stop 等待/真睡。 */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(double seconds);
    }

    private final Settings.LogQueueSettings settings;
    private final LogQueuePublisher publisher;
    private final LongSupplier clockNanos;
    private final Sleeper sleeper;
    private final BlockingQueue<String> queue;
    private final AtomicLong published = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();
    private final AtomicLong returned = new AtomicLong();
    private final AtomicLong deadLettered = new AtomicLong();
    private int publishAttempts = 0;
    private final Object warnLock = new Object();
    private long lastWarnNanos = Long.MIN_VALUE;
    private final Object stopLock = new Object();
    private volatile boolean stop = false;
    private volatile boolean closed = false;
    private volatile boolean healthy = false;
    private volatile long deadlineNanos = Long.MAX_VALUE;
    private volatile List<String> retry = List.of();
    private volatile Integer readyDepth = null;
    private boolean connected = false;
    private double backoff = BACKOFF_START_SECONDS;
    private final LogQueueAppender appender;
    private Thread thread;
    private ExecutorService depthExecutor;

    public LogQueueForwarder(Settings.LogQueueSettings settings, LogQueuePublisher publisher) {
        this(settings, publisher, true, System::nanoTime, null);
    }

    public LogQueueForwarder(Settings.LogQueueSettings settings, LogQueuePublisher publisher,
                             boolean startThread, LongSupplier clockNanos, Sleeper sleeper) {
        this.settings = settings;
        this.publisher = publisher;
        this.clockNanos = clockNanos == null ? System::nanoTime : clockNanos;
        this.sleeper = sleeper == null ? this::defaultSleep : sleeper;
        this.queue = new ArrayBlockingQueue<>(settings.queueSize);
        this.appender = new LogQueueAppender(this);
        if (startThread) {
            this.thread = new Thread(this::run, "log-queue");
            this.thread.setDaemon(true);
            this.thread.start();
        }
    }

    public Appender<ILoggingEvent> appender() {
        return appender;
    }

    public boolean isClosed() {
        return closed;
    }

    /** 入队（非阻塞）；队列满则计数丢弃，不抛。 */
    public void offer(String line) {
        if (line == null || !queue.offer(line)) {
            countDropped();
        }
    }

    /** 记一次"未能入队"（队列满或序列化失败）。 */
    public void countDropped() {
        dropped.incrementAndGet();
    }

    public LogQueueStats stats() {
        return new LogQueueStats(published.get(), dropped.get(), failures.get(),
                queue.size() + retry.size(), returned.get(), deadLettered.get());
    }

    /** {@code ok} / {@code error}：最近一次连接或发布是否成功。 */
    public String health() {
        return healthy ? "ok" : "error";
    }

    /** 在线程中采集队列深度并缓存，供 /metrics 渲染时零阻塞读取。 */
    public void refreshDepth() {
        if (publisher == null || !"ok".equals(health())) {
            return;
        }
        try {
            ExecutorService executor = depthExecutor();
            Future<Integer> future = executor.submit(() -> publisher.queueDepth());
            Integer depth = future.get(2, TimeUnit.SECONDS);
            if (depth != null) {
                readyDepth = depth;
            }
        } catch (Exception ignored) {
            // 深度是观测增强，失败不影响指标主体。
        }
    }

    private synchronized ExecutorService depthExecutor() {
        if (depthExecutor == null) {
            depthExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "log-queue-depth");
                t.setDaemon(true);
                return t;
            });
        }
        return depthExecutor;
    }

    /** Prometheus 文本（不带 label，风格同 extensions/metrics.py）。 */
    public String renderMetrics(boolean includeDepth) {
        LogQueueStats stats = stats();
        StringBuilder body = new StringBuilder();
        body.append("log_queue_published_total ").append(stats.published()).append('\n');
        body.append("log_queue_dropped_total ").append(stats.dropped()).append('\n');
        body.append("log_queue_publish_failures_total ").append(stats.failures()).append('\n');
        body.append("log_queue_pending ").append(stats.pending()).append('\n');
        if (stats.returned() > 0) {
            body.append("log_queue_returned_total ").append(stats.returned()).append('\n');
        }
        if (stats.deadLettered() > 0) {
            body.append("log_queue_dead_lettered_total ").append(stats.deadLettered()).append('\n');
        }
        if (includeDepth) {
            if (publisher != null && "ok".equals(health())) {
                try {
                    Integer depth = publisher.queueDepth();
                    if (depth != null) {
                        body.append("log_queue_ready ").append(depth).append('\n');
                    }
                } catch (Exception ignored) {
                    // 深度采集失败不渲染该行。
                }
            }
        } else if (readyDepth != null) {
            body.append("log_queue_ready ").append(readyDepth).append('\n');
        }
        return body.toString();
    }

    /** 关停：置停止标志，让线程排空队列（至多 drain_timeout_seconds）后退出。 */
    @Override
    public void close() {
        closed = true;
        deadlineNanos = clockNanos.getAsLong() + (long) (settings.drainTimeoutSeconds * 1_000_000_000L);
        stop = true;
        synchronized (stopLock) {
            stopLock.notifyAll();
        }
        Thread t = thread;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join((long) ((settings.drainTimeoutSeconds + 5.0) * 1000));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        ExecutorService executor;
        synchronized (this) {
            executor = depthExecutor;
            depthExecutor = null;
        }
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    private void run() {
        while (true) {
            try {
                if (!runOnce()) {
                    return;
                }
            } catch (Exception e) {
                // runOnce 已消化 publisher 的全部异常；走到这里只能是转发器
                // 自身的缺陷。线程静默死掉等于日志从此不再外送——重置连接
                // 状态、告警、退避后重来，而不是让守护线程无声退出。
                connected = false;
                healthy = false;
                LOG.error("log-queue: forwarder crashed; reconnecting", e);
                sleep(settings.reconnectMaxSeconds);
            }
        }
    }

    /** 执行一轮，返回是否应继续（测试直接调用它，不需要真线程）。 */
    boolean runOnce() {
        long now = clockNanos.getAsLong();
        if (stop && ((retry.isEmpty() && queue.isEmpty()) || now >= deadlineNanos)) {
            try {
                publisher.close();
            } catch (Exception ignored) {
                // 关闭是尽力而为。
            }
            return false;
        }
        if (!connected) {
            try {
                publisher.connect();
            } catch (Exception e) {
                healthy = false;
                warn("log-queue: cannot connect to {} ({}); retrying in background, logs are buffered locally",
                        AmqpSupport.endpoint(settings), e.getClass().getSimpleName());
                sleepBackoff(deadlineNanos == Long.MAX_VALUE ? null : deadlineNanos);
                return true;
            }
            connected = true;
            backoff = BACKOFF_START_SECONDS;
            healthy = true;
        }
        if (retry.isEmpty()) {
            String first;
            try {
                first = stop ? queue.poll()
                        : queue.poll((long) (settings.flushIntervalSeconds * 1000), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                try {
                    publisher.close();
                } catch (Exception ignored) {
                    // 关闭是尽力而为。
                }
                return false;
            }
            if (first == null) {
                try {
                    publisher.keepalive();
                } catch (Exception e) {
                    healthy = false;
                    connected = false;
                    warn("log-queue: keepalive failed ({}); reconnecting", e.getClass().getSimpleName());
                    sleepBackoff(deadlineNanos == Long.MAX_VALUE ? null : deadlineNanos);
                }
                return true;
            }
            List<String> batch = new ArrayList<>();
            batch.add(first);
            while (batch.size() < settings.batchSize) {
                String next = queue.poll();
                if (next == null) {
                    break;
                }
                batch.add(next);
            }
            retry = List.copyOf(batch);
        }
        List<String> batch = retry;
        try {
            publisher.publish(batch);
            publishAttempts = 0;
        } catch (Exception e) {
            failures.incrementAndGet();
            healthy = false;
            connected = false;
            String reason = e.getClass().getSimpleName() + ": " + (e.getMessage() == null ? "" : e.getMessage());
            if (reason.toLowerCase(java.util.Locale.ROOT).contains("returned")) {
                returned.addAndGet(batch.size());
            }
            publishAttempts++;
            if (publishAttempts >= 5) {
                try {
                    publisher.deadLetter(batch, reason);
                    deadLettered.addAndGet(batch.size());
                    retry = List.of();
                    publishAttempts = 0;
                    warn("log-queue: publish failed {} times; moved {} message(s) to DLQ",
                            5, batch.size());
                    return true;
                } catch (Exception deadError) {
                    warn("log-queue: dead-letter publish failed ({}); keeping {} message(s) for retry",
                            deadError.getClass().getSimpleName(), batch.size());
                }
            }
            warn("log-queue: publish failed ({}); keeping {} message(s) for retry",
                    e.getClass().getSimpleName(), batch.size());
            sleepBackoff(deadlineNanos == Long.MAX_VALUE ? null : deadlineNanos);
            return true;
        }
        retry = List.of();
        backoff = BACKOFF_START_SECONDS;
        healthy = true;
        published.addAndGet(batch.size());
        return true;
    }

    private void sleepBackoff(Long deadline) {
        double delay = backoff;
        backoff = Math.min(backoff * 2, settings.reconnectMaxSeconds);
        if (deadline == null) {
            if (delay > 0) {
                sleep(delay);
            }
            return;
        }
        double remaining = Math.max((deadline - clockNanos.getAsLong()) / 1_000_000_000.0, 0.0);
        double budget = Math.min(delay, remaining + CLOCK_GRID_SECONDS);
        if (budget > 0) {
            sleep(budget);
        }
    }

    private void sleep(double seconds) {
        sleeper.sleep(seconds);
    }

    private void defaultSleep(double seconds) {
        long millis = (long) (seconds * 1000);
        int nanos = (int) ((seconds * 1000 - millis) * 1_000_000);
        if (stop) {
            try {
                Thread.sleep(millis, nanos);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        synchronized (stopLock) {
            if (!stop) {
                try {
                    stopLock.wait(millis, nanos);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } else {
                try {
                    Thread.sleep(millis, nanos);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private void warn(String format, Object... args) {
        long now = clockNanos.getAsLong();
        synchronized (warnLock) {
            if (lastWarnNanos != Long.MIN_VALUE
                    && now - lastWarnNanos < (long) (WARN_INTERVAL_SECONDS * 1_000_000_000L)) {
                return;
            }
            lastWarnNanos = now;
        }
        LOG.warn(format, args);
    }
}
