package io.github.paopaonb666.agentbase.core.run;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Finalizer（W2 v3 §6.4/§7.4）：终态后的幂等收尾——抢占
 * finalizer_claim_token → 树尾回写（墓碑存在时跳过）→ memory capture 派发
 * → 仅成功终态触发 compaction → 写 finalized_at。所有步骤可重入，崩在
 * 中间由 W3 维护线程扫 ended_at IS NOT NULL AND finalized_at IS NULL 补跑。
 */
public final class RunFinalizer {

    private static final Logger LOG = LoggerFactory.getLogger(RunFinalizer.class);
    private static final long CLAIM_STALE_SECONDS = 60;

    @FunctionalInterface
    public interface TreeTailWriter extends java.util.function.Consumer<RunRecord> {
        void appendTail(RunRecord run);

        @Override
        default void accept(RunRecord run) {
            appendTail(run);
        }
    }

    @FunctionalInterface
    public interface CaptureDispatcher extends java.util.function.Consumer<RunRecord> {
        void dispatch(RunRecord run);

        @Override
        default void accept(RunRecord run) {
            dispatch(run);
        }
    }

    @FunctionalInterface
    public interface CompactionTrigger extends java.util.function.Consumer<RunRecord> {
        void onSucceeded(RunRecord run);

        @Override
        default void accept(RunRecord run) {
            onSucceeded(run);
        }
    }

    private final RunStore store;
    private final TreeTailWriter treeTailWriter;
    private final CaptureDispatcher captureDispatcher;
    private final CompactionTrigger compactionTrigger;

    public RunFinalizer(RunStore store, TreeTailWriter treeTailWriter,
                        CaptureDispatcher captureDispatcher,
                        CompactionTrigger compactionTrigger) {
        this.store = Objects.requireNonNull(store, "store");
        this.treeTailWriter = treeTailWriter;
        this.captureDispatcher = captureDispatcher;
        this.compactionTrigger = compactionTrigger;
    }

    public RunFinalizer(RunStore store) {
        this(store, null, null, null);
    }

    /**
     * 尝试完成一个终态 run 的收尾；返回 true 表示本次赢得 claim 并写入
     * finalized_at，false 表示未终态/已完成/被其他实例抢占。
     */
    public boolean finalizeRun(String runId) {
        final String[] tokenHolder = new String[1];
        RunRecord claimed = store.inTransaction(tx -> {
            RunRecord run = tx.lockRun(runId);
            if (run == null || run.endedAt() == null || run.finalizedAt() != null) {
                return null;
            }
            Instant now = tx.now();
            if (run.finalizerClaimToken() != null && run.finalizerClaimedAt() != null
                    && run.finalizerClaimedAt().plusSeconds(CLAIM_STALE_SECONDS).isAfter(now)) {
                return null;
            }
            String token = UUID.randomUUID().toString();
            RunRecord updated = RunRecord.builder(run)
                    .finalizerClaimToken(token)
                    .finalizerClaimedAt(now)
                    .build();
            tx.updateRun(updated);
            tokenHolder[0] = token;
            return updated;
        });
        if (claimed == null) {
            return false;
        }
        boolean deleted = store.isThreadDeleted(claimed.threadId());
        if (!deleted) {
            runHook("tree-tail", claimed, treeTailWriter);
            runHook("capture", claimed, captureDispatcher);
        }
        if (isSuccess(claimed)) {
            runHook("compaction", claimed, compactionTrigger);
        }
        String token = tokenHolder[0];
        Boolean done = store.inTransaction(tx -> {
            RunRecord run = tx.lockRun(runId);
            if (run == null || run.finalizedAt() != null
                    || !Objects.equals(run.finalizerClaimToken(), token)) {
                return false;
            }
            tx.updateRun(RunRecord.builder(run)
                    .finalizedAt(tx.now())
                    .build());
            return true;
        });
        return Boolean.TRUE.equals(done);
    }

    /** v3 §2.3：仅 succeeded（DONE/PARTIAL）终态触发 compaction。 */
    public static boolean isSuccess(RunRecord run) {
        return run != null && run.status() == RunStatus.SUCCEEDED
                && ("done".equals(run.outcome()) || "partial".equals(run.outcome()));
    }

    private static void runHook(String name, RunRecord run,
                                java.util.function.Consumer<RunRecord> hook) {
        if (hook == null) {
            return;
        }
        try {
            hook.accept(run);
        } catch (RuntimeException e) {
            LOG.warn("finalizer: {} hook 失败（不影响 finalized_at 写入；可重入补跑）run={}：{}",
                    name, run.runId(), e.toString());
        }
    }
}
