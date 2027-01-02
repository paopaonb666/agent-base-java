package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.config.Settings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;

/**
 * 周期维护（W3 v3 §5.3/§6.3）：过期租约回收（限流批，autoTakeover 决定重排
 * 或落 interrupted）、陈旧 queued 重发、陈旧 interrupted 过期、保留期清理
 * （遵守 RETENTION_ENABLED/DRY_RUN）、Finalizer 补跑。每轮各步独立事务，
 * 以条件更新/行锁自协调，多副本安全。
 */
public final class RunMaintenance {

    private static final Logger LOG = LoggerFactory.getLogger(RunMaintenance.class);

    public record Result(int expiredLeases, int staleQueuedRequeued, int interruptedExpired,
                         int purgedRuns, int purgedEvents, int purgedSteers, int finalized,
                         int staleWorkersStopped) {
    }

    private final RunStore store;
    private final RunService service;
    private final RunFinalizer finalizer;
    private final Settings settings;
    private final boolean autoTakeover;
    private final int retentionBatchSize;

    public RunMaintenance(RunStore store, RunService service, RunFinalizer finalizer,
                          Settings settings, boolean autoTakeover) {
        this.store = Objects.requireNonNull(store, "store");
        this.service = Objects.requireNonNull(service, "service");
        this.finalizer = finalizer;
        this.settings = settings == null ? new Settings() : settings;
        this.autoTakeover = autoTakeover;
        this.retentionBatchSize = 500;
    }

    public Result runOnce() {
        Settings.RunSettings run = settings.run;
        int expired = 0;
        for (String runId : safe(store.findExpiredLeaseRunIds(run.reaperBatch))) {
            try {
                if (service.reapExpiredLease(runId, autoTakeover)) {
                    expired++;
                }
            } catch (RuntimeException e) {
                LOG.warn("run-maintenance: 过期租约回收失败 run={}：{}", runId, e.toString());
            }
        }
        int requeued = 0;
        for (String runId : safe(store.findStaleQueuedRunIds(run.queueStaleSeconds, run.reaperBatch))) {
            try {
                if (service.resendStaleQueued(runId, run.queueStaleSeconds)) {
                    requeued++;
                }
            } catch (RuntimeException e) {
                LOG.warn("run-maintenance: 陈旧 queued 重发失败 run={}：{}", runId, e.toString());
            }
        }
        int interruptedExpired = 0;
        for (String runId : safe(store.findStaleInterruptedRunIds(
                run.interruptedTtlSeconds, run.reaperBatch))) {
            try {
                if (service.expireInterrupted(runId, run.interruptedTtlSeconds)) {
                    interruptedExpired++;
                }
            } catch (RuntimeException e) {
                LOG.warn("run-maintenance: interrupted 过期失败 run={}：{}", runId, e.toString());
            }
        }
        int purgedRuns = 0;
        int purgedEvents = 0;
        int purgedSteers = 0;
        if (settings.retention.enabled) {
            if (settings.retention.dryRun) {
                LOG.info("run-maintenance: retention dry_run=true，跳过删除（runRetentionDays={}，eventsRetentionDays={}）",
                        run.retentionDays, run.eventsRetentionDays);
            } else {
                try {
                    RunStore.RetentionResult purged = store.purgeExpiredRuns(
                            run.retentionDays, run.eventsRetentionDays, retentionBatchSize);
                    purgedRuns = purged.runs();
                    purgedEvents = purged.events();
                    purgedSteers = purged.steers();
                } catch (RuntimeException e) {
                    LOG.warn("run-maintenance: 保留期清理失败：{}", e.toString());
                }
            }
        }
        int finalized = 0;
        if (finalizer != null) {
            for (String runId : safe(store.findUnfinalizedRunIds(run.reaperBatch))) {
                try {
                    if (finalizer.finalizeRun(runId)) {
                        finalized++;
                    }
                } catch (RuntimeException e) {
                    LOG.warn("run-maintenance: Finalizer 补跑失败 run={}：{}", runId, e.toString());
                }
            }
        }
        int staleWorkersStopped = 0;
        try {
            staleWorkersStopped = store.markStaleWorkersStopped(
                    Math.max(1, run.heartbeatSeconds) * 3);
        } catch (RuntimeException e) {
            LOG.warn("run-maintenance: 陈旧 worker 清理失败：{}", e.toString());
        }
        RunHealth.recordMaintenance(expired);
        return new Result(expired, requeued, interruptedExpired,
                purgedRuns, purgedEvents, purgedSteers, finalized, staleWorkersStopped);
    }

    private static List<String> safe(List<String> ids) {
        return ids == null ? List.of() : ids;
    }
}
