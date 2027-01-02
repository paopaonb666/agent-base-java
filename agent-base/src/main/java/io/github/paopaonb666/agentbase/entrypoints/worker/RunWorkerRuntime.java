package io.github.paopaonb666.agentbase.entrypoints.worker;

import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.run.RunHealth;
import io.github.paopaonb666.agentbase.core.run.RunMaintenance;
import io.github.paopaonb666.agentbase.core.run.RunOutboxRelay;
import io.github.paopaonb666.agentbase.extensions.runqueue.RunQueueConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

/**
 * worker 三合一运行时（W3）：consumer + relay + maintenance 生命周期与
 * 优雅关闭（shutdown hook 调用 {@link #shutdown()}）。各角色可独立开关，
 * 多副本安全由条件更新/行锁/outbox 两阶段保证。
 */
public final class RunWorkerRuntime implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(RunWorkerRuntime.class);
    private static final long RELAY_INTERVAL_MS = 1_000L;
    private static final long CONSUMER_INTERVAL_MS = 15_000L;

    private final Settings settings;
    private final AgentRuntime runtime;
    private final RunWorker worker;
    private final RunQueueConsumer consumer;
    private final RunOutboxRelay relay;
    private final RunMaintenance maintenance;
    private static final io.github.paopaonb666.agentbase.core.run.ClusterCoordinator COORDINATOR =
            new io.github.paopaonb666.agentbase.core.run.ClusterCoordinator();
    private final Object lifecycle = new Object();
    private volatile boolean running;
    private Thread relayThread;
    private Thread maintenanceThread;
    private Thread heartbeatThread;

    public RunWorkerRuntime(Settings settings, AgentRuntime runtime, RunWorker worker,
                            RunQueueConsumer consumer, RunOutboxRelay relay,
                            RunMaintenance maintenance) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.worker = Objects.requireNonNull(worker, "worker");
        this.consumer = consumer;
        this.relay = relay;
        this.maintenance = maintenance;
    }

    public void start() {
        synchronized (lifecycle) {
            if (running) {
                return;
            }
            running = true;
            boolean relayEnabled = relay != null;
            boolean maintenanceEnabled = maintenance != null;
            boolean consumerEnabled = consumer != null;
            RunHealth.configure(maintenanceEnabled, relayEnabled, consumerEnabled,
                    settings.run.reaperIntervalSeconds * 1000L, RELAY_INTERVAL_MS,
                    CONSUMER_INTERVAL_MS);
            if (runtime.runStore() != null) {
                heartbeatOnce();
                long heartbeatMillis = Math.max(1, settings.run.heartbeatSeconds) * 1000L;
                heartbeatThread = new Thread(() -> {
                    while (running) {
                        sleepQuietly(heartbeatMillis);
                        if (!running) break;
                        heartbeatOnce();
                    }
                }, "run-worker-heartbeat");
                heartbeatThread.setDaemon(true);
                heartbeatThread.start();
            }
            if (relayEnabled) {
                relayThread = new Thread(() -> {
                    while (running) {
                        try {
                            relay.relayOnce();
                        } catch (RuntimeException e) {
                            RunHealth.recordRelayFailure();
                            LOG.warn("run-relay: 本轮失败：{}", e.toString());
                        }
                        sleepQuietly(RELAY_INTERVAL_MS);
                    }
                }, "run-outbox-relay");
                relayThread.setDaemon(true);
                relayThread.start();
            }
            if (maintenanceEnabled) {
                long interval = Math.max(1, settings.run.reaperIntervalSeconds) * 1000L;
                maintenanceThread = new Thread(() -> {
                    while (running) {
                        try {
                            if (COORDINATOR.tryAcquire("maintenance", worker.ownerId(),
                                    Math.max(1, settings.run.heartbeatSeconds * 3))) {
                                maintenance.runOnce();
                            }
                        } catch (RuntimeException e) {
                            LOG.warn("run-maintenance: 本轮失败：{}", e.toString());
                        }
                        sleepQuietly(interval);
                    }
                }, "run-maintenance");
                maintenanceThread.setDaemon(true);
                maintenanceThread.start();
            }
            if (consumerEnabled) {
                consumer.start();
            }
        }
    }

    public void shutdown() {
        Thread r;
        Thread m;
        synchronized (lifecycle) {
            if (!running) {
                return;
            }
            running = false;
            r = relayThread;
            m = maintenanceThread;
        }
        if (consumer != null) {
            // 先停消费再 drain：否则 yield 后的重排消息可能被正在停机的旧 worker
            // 领取并因 draining 直接 ack 丢弃（T20 长工具 drain 实测竞态）。
            consumer.stopConsuming();
        }
        LOG.info("run-worker: 开始停机 drain（timeout={}s）", settings.run.drainTimeoutSeconds);
        try {
            worker.drainAndStop(settings.run.drainTimeoutSeconds);
        } catch (RuntimeException e) {
            LOG.warn("run-worker: drain 异常：{}", e.toString());
        }
        if (consumer != null) {
            consumer.close();
        }
        if (r != null) {
            r.interrupt();
        }
        if (m != null) {
            m.interrupt();
        }
        if (heartbeatThread != null) {
            heartbeatThread.interrupt();
        }
        joinQuietly(r);
        joinQuietly(m);
        joinQuietly(heartbeatThread);
        COORDINATOR.release("maintenance", worker.ownerId());
        RunHealth.reset();
        if (runtime.runStore() != null) {
            try {
                runtime.runStore().markWorkerStopped(worker.ownerId());
            } catch (RuntimeException e) {
                LOG.debug("run-worker: markWorkerStopped 异常：{}", e.toString());
            }
        }
        try {
            runtime.close();
        } catch (RuntimeException e) {
            LOG.debug("run-worker: runtime.close 异常：{}", e.toString());
        }
        LOG.info("run-worker: 停机完成");
    }

    @Override
    public void close() {
        shutdown();
    }

    private void heartbeatOnce() {
        try {
            runtime.runStore().heartbeatWorker(worker.ownerId(), "worker");
        } catch (RuntimeException e) {
            LOG.warn("run-worker: 心跳写入失败：{}", e.toString());
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void joinQuietly(Thread thread) {
        if (thread == null) {
            return;
        }
        try {
            thread.join(2_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
