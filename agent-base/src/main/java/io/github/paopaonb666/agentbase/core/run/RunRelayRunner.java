package io.github.paopaonb666.agentbase.core.run;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

/** 后台 relay 循环（W3：app queue 模式兜底 / 独立 worker 均可复用）。 */
public final class RunRelayRunner implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(RunRelayRunner.class);

    private final RunOutboxRelay relay;
    private final long intervalMs;
    private final AutoCloseable resource;
    private volatile boolean running;
    private Thread thread;

    public RunRelayRunner(RunOutboxRelay relay, long intervalMs) {
        this(relay, intervalMs, null);
    }

    public RunRelayRunner(RunOutboxRelay relay, long intervalMs, AutoCloseable resource) {
        this.relay = Objects.requireNonNull(relay, "relay");
        this.intervalMs = Math.max(100L, intervalMs);
        this.resource = resource;
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        RunHealth.configure(false, true, false, 15_000L, intervalMs, 15_000L);
        thread = new Thread(() -> {
            while (running) {
                try {
                    relay.relayOnce();
                } catch (RuntimeException e) {
                    RunHealth.recordRelayFailure();
                    LOG.warn("run-relay: 本轮失败：{}", e.toString());
                }
                try {
                    Thread.sleep(intervalMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }, "run-outbox-relay-app");
        thread.setDaemon(true);
        thread.start();
    }

    @Override
    public synchronized void close() {
        running = false;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(2_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            thread = null;
        }
        if (resource != null) {
            try {
                resource.close();
            } catch (Exception e) {
                LOG.debug("run-relay: 关闭资源失败：{}", e.toString());
            }
        }
    }
}
