package io.github.paopaonb666.agentbase.core.run;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 租约心跳（W2 v3 §6.1）：共享 4 线程调度池；每 tick 调
 * {@link RunStore#heartbeat}。影响 0 行 = 确定易主/已终止 → 立即自弃；
 * SQLException/连接失败 ≠ 租约丢失 → 只有本地单调时钟估算的租约临界
 * （lease - grace）才中止，否则 WARN 后下个 tick 重试。
 */
public final class HeartbeatLoop implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(HeartbeatLoop.class);
    private static final ScheduledExecutorService POOL = Executors.newScheduledThreadPool(4, r -> {
        Thread t = new Thread(r, "run-heartbeat");
        t.setDaemon(true);
        return t;
    });

    public enum TickResult { OK, LOST, UNREACHABLE, TRANSIENT }

    /** 心跳续约端口（生产=RunStore::heartbeat；测试可注入故障）。 */
    @FunctionalInterface
    public interface HeartbeatProbe {
        boolean renew(RunLease lease, int leaseSeconds);
    }

    private final HeartbeatProbe probe;
    private final RunLease lease;
    private final int leaseSeconds;
    private final int heartbeatSeconds;
    private final Runnable onLeaseLost;
    private final Runnable onLeaseUnreachable;
    private final AtomicBoolean aborted = new AtomicBoolean();
    private volatile long lastRenewedNanos = System.nanoTime();
    private volatile ScheduledFuture<?> future;

    public HeartbeatLoop(RunStore store, RunLease lease, int leaseSeconds, int heartbeatSeconds,
                         Runnable onLeaseLost, Runnable onLeaseUnreachable) {
        this(lease, leaseSeconds, heartbeatSeconds,
                (l, s) -> Objects.requireNonNull(store, "store").heartbeat(l, s),
                onLeaseLost, onLeaseUnreachable);
    }

    public HeartbeatLoop(RunLease lease, int leaseSeconds, int heartbeatSeconds,
                         HeartbeatProbe probe, Runnable onLeaseLost,
                         Runnable onLeaseUnreachable) {
        this.probe = Objects.requireNonNull(probe, "probe");
        this.lease = Objects.requireNonNull(lease, "lease");
        this.leaseSeconds = Math.max(1, leaseSeconds);
        this.heartbeatSeconds = Math.max(1, heartbeatSeconds);
        this.onLeaseLost = onLeaseLost == null ? () -> { } : onLeaseLost;
        this.onLeaseUnreachable = onLeaseUnreachable == null ? () -> { } : onLeaseUnreachable;
    }

    public synchronized void start() {
        if (future != null && !future.isDone()) {
            return;
        }
        lastRenewedNanos = System.nanoTime();
        future = POOL.scheduleAtFixedRate(this::safeTick, heartbeatSeconds, heartbeatSeconds,
                TimeUnit.SECONDS);
    }

    public TickResult tick() {
        if (aborted.get()) {
            return TickResult.LOST;
        }
        try {
            boolean renewed = probe.renew(lease, leaseSeconds);
            if (!renewed) {
                if (aborted.compareAndSet(false, true)) {
                    onLeaseLost.run();
                    cancelFuture();
                }
                return TickResult.LOST;
            }
            lastRenewedNanos = System.nanoTime();
            return TickResult.OK;
        } catch (RuntimeException e) {
            long elapsedNanos = System.nanoTime() - lastRenewedNanos;
            long graceSeconds = Math.min(5, leaseSeconds / 6);
            long limitNanos = Math.max(1, leaseSeconds - graceSeconds) * 1_000_000_000L;
            if (elapsedNanos > limitNanos) {
                if (aborted.compareAndSet(false, true)) {
                    LOG.warn("run heartbeat: 本地租约临界（elapsedMs={}，lease={}s），自弃 run={}",
                            elapsedNanos / 1_000_000, leaseSeconds, lease.runId());
                    onLeaseUnreachable.run();
                    cancelFuture();
                }
                return TickResult.UNREACHABLE;
            }
            LOG.warn("run heartbeat: DB 不可达，继续重试（run={}，{}）",
                    lease.runId(), e.getMessage());
            return TickResult.TRANSIENT;
        }
    }

    /** 测试钩子：把本地续约时刻往前拨 elapsedSeconds，模拟 DB 长时间不可达。 */
    void ageLastRenewalSeconds(long elapsedSeconds) {
        lastRenewedNanos = System.nanoTime() - elapsedSeconds * 1_000_000_000L;
    }

    public boolean aborted() {
        return aborted.get();
    }

    private void safeTick() {
        try {
            tick();
        } catch (RuntimeException e) {
            LOG.warn("run heartbeat: tick 异常（忽略，下 tick 重试）: {}", e.getMessage());
        }
    }

    private void cancelFuture() {
        ScheduledFuture<?> current = future;
        if (current != null) {
            current.cancel(false);
        }
    }

    @Override
    public synchronized void close() {
        cancelFuture();
    }
}
