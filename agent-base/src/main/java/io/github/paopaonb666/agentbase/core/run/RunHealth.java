package io.github.paopaonb666.agentbase.core.run;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Run 引擎运行态健康/指标（W3 v3 §6.3）：relay / maintenance / consumer
 * 各自心跳时间与 outbox/lease 观测；由 /health、/metrics、/v1/ops/status
 * 读取。进程内静态口径（inline 模式不启动引擎时组件缺席）。
 */
public final class RunHealth {

    private static final AtomicLong RELAY_ROUNDS = new AtomicLong();
    private static final AtomicLong RELAY_FAILURES = new AtomicLong();
    private static final AtomicLong PUBLISH_FAILURES = new AtomicLong();
    private static final AtomicLong MAINTENANCE_ROUNDS = new AtomicLong();
    private static final AtomicLong CONSUMER_DELIVERIES = new AtomicLong();
    private static final AtomicLong CONSUMER_FAILURES = new AtomicLong();
    private static final AtomicLong DRAIN_YIELDS = new AtomicLong();
    private static final AtomicLong EXPIRED_LEASES_GAUGE = new AtomicLong();
    private static final AtomicLong OUTBOX_PENDING = new AtomicLong();
    private static final AtomicLong OUTBOX_DEAD = new AtomicLong();
    private static final AtomicLong OUTBOX_INFLIGHT = new AtomicLong();
    private static final AtomicLong OUTBOX_OLDEST_PENDING_SECONDS = new AtomicLong();

    private static volatile boolean engineActive;
    private static volatile boolean maintenanceEnabled;
    private static volatile boolean relayEnabled;
    private static volatile boolean consumerEnabled;
    private static volatile long maintenanceIntervalMs = 15_000L;
    private static volatile long relayIntervalMs = 1_000L;
    private static volatile long consumerIntervalMs = 15_000L;
    private static volatile long lastMaintenanceAtMs;
    private static volatile long lastRelayAtMs;
    private static volatile long lastConsumerAtMs;

    private RunHealth() {
    }

    public static void configure(boolean maintenance, boolean relay, boolean consumer,
                                 long maintenanceMs, long relayMs, long consumerMs) {
        engineActive = maintenance || relay || consumer;
        maintenanceEnabled = maintenance;
        relayEnabled = relay;
        consumerEnabled = consumer;
        maintenanceIntervalMs = Math.max(1_000L, maintenanceMs);
        relayIntervalMs = Math.max(100L, relayMs);
        consumerIntervalMs = Math.max(1_000L, consumerMs);
        lastMaintenanceAtMs = System.currentTimeMillis();
        lastRelayAtMs = System.currentTimeMillis();
        lastConsumerAtMs = System.currentTimeMillis();
    }

    public static void recordRelay(long pending, long dead, long inflight,
                                   long oldestPendingSeconds, long publishFailures) {
        lastRelayAtMs = System.currentTimeMillis();
        RELAY_ROUNDS.incrementAndGet();
        OUTBOX_PENDING.set(pending);
        OUTBOX_DEAD.set(dead);
        OUTBOX_INFLIGHT.set(inflight);
        OUTBOX_OLDEST_PENDING_SECONDS.set(oldestPendingSeconds);
        PUBLISH_FAILURES.set(publishFailures);
    }

    public static void recordRelayFailure() {
        RELAY_FAILURES.incrementAndGet();
        PUBLISH_FAILURES.incrementAndGet();
    }

    public static void recordMaintenance(long expiredLeases) {
        lastMaintenanceAtMs = System.currentTimeMillis();
        MAINTENANCE_ROUNDS.incrementAndGet();
        EXPIRED_LEASES_GAUGE.set(Math.max(0, expiredLeases));
    }

    public static void recordConsumerActivity() {
        lastConsumerAtMs = System.currentTimeMillis();
    }

    public static void recordConsumerDelivery(boolean ok) {
        lastConsumerAtMs = System.currentTimeMillis();
        CONSUMER_DELIVERIES.incrementAndGet();
        if (!ok) {
            CONSUMER_FAILURES.incrementAndGet();
        }
    }

    public static void recordDrainYield() {
        DRAIN_YIELDS.incrementAndGet();
    }

    public static boolean active() {
        return engineActive;
    }

    public static String lastMaintenanceAt() {
        long t = lastMaintenanceAtMs;
        return t <= 0 ? null : java.time.Instant.ofEpochMilli(t).toString();
    }

    public static void reset() {
        engineActive = false;
        maintenanceEnabled = false;
        relayEnabled = false;
        consumerEnabled = false;
        lastMaintenanceAtMs = 0;
        lastRelayAtMs = 0;
        lastConsumerAtMs = 0;
        RELAY_ROUNDS.set(0);
        RELAY_FAILURES.set(0);
        PUBLISH_FAILURES.set(0);
        MAINTENANCE_ROUNDS.set(0);
        CONSUMER_DELIVERIES.set(0);
        CONSUMER_FAILURES.set(0);
        DRAIN_YIELDS.set(0);
        EXPIRED_LEASES_GAUGE.set(0);
        OUTBOX_PENDING.set(0);
        OUTBOX_DEAD.set(0);
        OUTBOX_INFLIGHT.set(0);
        OUTBOX_OLDEST_PENDING_SECONDS.set(0);
    }

    /** /health 组件：run_worker / run_outbox / run_lease（仅引擎启动后出现）。 */
    public static Map<String, String> healthComponents() {
        if (!engineActive) {
            return Map.of();
        }
        long now = System.currentTimeMillis();
        Map<String, String> out = new LinkedHashMap<>();
        boolean workerOk = true;
        if (maintenanceEnabled && now - lastMaintenanceAtMs > 3 * maintenanceIntervalMs) {
            workerOk = false;
        }
        if (relayEnabled && now - lastRelayAtMs > 3 * relayIntervalMs) {
            workerOk = false;
        }
        if (consumerEnabled && now - lastConsumerAtMs > 3 * consumerIntervalMs) {
            workerOk = false;
        }
        out.put("run_worker", workerOk ? "ok" : "degraded");
        boolean outboxOk = OUTBOX_DEAD.get() == 0 && OUTBOX_OLDEST_PENDING_SECONDS.get() <= 60;
        out.put("run_outbox", outboxOk ? "ok" : "degraded");
        out.put("run_lease", EXPIRED_LEASES_GAUGE.get() == 0 ? "ok" : "degraded");
        return out;
    }

    public static String renderMetrics() {
        StringBuilder sb = new StringBuilder();
        sb.append("run_outbox_pending ").append(OUTBOX_PENDING.get()).append('\n');
        sb.append("run_outbox_dead_total ").append(OUTBOX_DEAD.get()).append('\n');
        sb.append("run_outbox_inflight ").append(OUTBOX_INFLIGHT.get()).append('\n');
        sb.append("run_outbox_publish_failures_total ").append(PUBLISH_FAILURES.get()).append('\n');
        sb.append("run_outbox_oldest_pending_seconds ")
                .append(OUTBOX_OLDEST_PENDING_SECONDS.get()).append('\n');
        sb.append("run_lease_expired_gauge ").append(EXPIRED_LEASES_GAUGE.get()).append('\n');
        sb.append("run_relay_rounds_total ").append(RELAY_ROUNDS.get()).append('\n');
        sb.append("run_relay_failures_total ").append(RELAY_FAILURES.get()).append('\n');
        sb.append("run_maintenance_rounds_total ").append(MAINTENANCE_ROUNDS.get()).append('\n');
        sb.append("run_consumer_deliveries_total ").append(CONSUMER_DELIVERIES.get()).append('\n');
        sb.append("run_consumer_failures_total ").append(CONSUMER_FAILURES.get()).append('\n');
        sb.append("run_drain_yields_total ").append(DRAIN_YIELDS.get()).append('\n');
        return sb.toString();
    }
}
