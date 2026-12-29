package io.github.paopaonb666.agentbase.core.run;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Outbox 两阶段 relay（W3 v3 §5.2）：
 * TX1 领取 pending（FOR UPDATE SKIP LOCKED）→ 事务外发布（publisher confirm）→
 * TX2 结算 published / 失败退避回 pending / 达 20 次 dead；inflight 残留
 * 120s 自动回 pending。网络发布不持行锁。
 */
public final class RunOutboxRelay {

    private static final Logger LOG = LoggerFactory.getLogger(RunOutboxRelay.class);

    @FunctionalInterface
    public interface Publisher {
        void publish(RunOutboxEvent event) throws Exception;
    }

    public static final int INFLIGHT_STALE_SECONDS = 120;
    public static final int MAX_ATTEMPTS = 20;

    private final RunStore store;
    private final Publisher publisher;
    private final String instanceId;
    private final int batchSize;
    private final AtomicLong publishedTotal = new AtomicLong();
    private final AtomicLong publishFailures = new AtomicLong();
    private final AtomicLong recoveredInflight = new AtomicLong();

    public RunOutboxRelay(RunStore store, Publisher publisher, String instanceId, int batchSize) {
        this.store = Objects.requireNonNull(store, "store");
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        this.instanceId = instanceId == null || instanceId.isEmpty()
                ? "relay-" + java.util.UUID.randomUUID() : instanceId;
        this.batchSize = Math.max(1, batchSize);
    }

    public String instanceId() {
        return instanceId;
    }

    public long publishedTotal() {
        return publishedTotal.get();
    }

    public long publishFailures() {
        return publishFailures.get();
    }

    public long recoveredInflight() {
        return recoveredInflight.get();
    }

    /** 执行一轮：残留自愈 → 领批 → 发布 → 结算；返回本轮成功发布条数。 */
    public int relayOnce() {
        try {
            int recovered = store.resetStaleOutboxInflight(INFLIGHT_STALE_SECONDS);
            if (recovered > 0) {
                recoveredInflight.addAndGet(recovered);
            }
        } catch (RuntimeException e) {
            LOG.warn("run-outbox-relay: inflight 自愈失败：{}", e.toString());
        }
        List<RunOutboxEvent> batch;
        try {
            batch = store.claimOutboxBatch(instanceId, batchSize);
        } catch (RuntimeException e) {
            RunHealth.recordRelayFailure();
            LOG.warn("run-outbox-relay: 领取批次失败：{}", e.toString());
            return 0;
        }
        int published = 0;
        for (RunOutboxEvent event : batch) {
            try {
                publisher.publish(event);
                if (store.markOutboxPublished(event.eventId(), instanceId)) {
                    published++;
                    publishedTotal.incrementAndGet();
                }
            } catch (Exception e) {
                publishFailures.incrementAndGet();
                LOG.warn("run-outbox-relay: 发布失败 event={} attempts={}：{}",
                        event.eventId(), event.attempts() + 1, e.toString());
                try {
                    store.markOutboxFailure(event.eventId(), instanceId);
                } catch (RuntimeException markError) {
                    LOG.warn("run-outbox-relay: 失败结算写库失败（由 inflight 120s 自愈兜底）：{}",
                            markError.toString());
                }
            }
        }
        try {
            RunStore.OutboxStats stats = store.outboxStats();
            RunHealth.recordRelay(stats.pending(), stats.dead(), stats.inflight(),
                    stats.oldestPendingSeconds(), publishFailures.get());
        } catch (RuntimeException e) {
            LOG.debug("run-outbox-relay: 观测刷新失败：{}", e.toString());
        }
        return published;
    }
}
