package io.github.paopaonb666.agentbase.core.run;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 新 Run 引擎的顶层执行上下文（W2）：由 RunExecutor 创建并传入
 * CompiledGraph.streamWithTermination(..., execCtx)。旧路径 execCtx=null
 * 保持 0.5.0 行为逐字节不变。
 */
public final class RunExecutionContext {

    private final RunRecord run;
    private final RunLease lease;
    private final RunCommitter committer;
    private final RunEventCollector collector;
    private final UsageLedger ledger;
    private final RunStore store;
    private final LeaseGuard leaseGuard;
    private final AtomicBoolean leaseLost = new AtomicBoolean();
    private final AtomicBoolean localCancel = new AtomicBoolean();

    public RunExecutionContext(RunRecord run, RunLease lease, RunCommitter committer,
                               RunEventCollector collector, UsageLedger ledger,
                               RunStore store, LeaseGuard leaseGuard) {
        this.run = Objects.requireNonNull(run, "run");
        this.lease = Objects.requireNonNull(lease, "lease");
        this.committer = Objects.requireNonNull(committer, "committer");
        this.collector = Objects.requireNonNull(collector, "collector");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.store = Objects.requireNonNull(store, "store");
        this.leaseGuard = leaseGuard == null ? new DbLeaseGuard(store, lease) : leaseGuard;
    }

    public RunRecord run() { return run; }
    public String runId() { return run.runId(); }
    public String threadId() { return run.threadId(); }
    public RunKind kind() { return run.kind(); }
    public int attempt() { return lease.attempt(); }
    public RunLease lease() { return lease; }
    public RunCommitter committer() { return committer; }
    public RunEventCollector collector() { return collector; }
    public UsageLedger ledger() { return ledger; }
    public RunStore store() { return store; }
    public LeaseGuard leaseGuard() { return leaseGuard; }

    public void abortLeaseLost() {
        leaseLost.set(true);
    }

    public boolean leaseLost() {
        return leaseLost.get();
    }

    public void requestLocalCancel() {
        localCancel.set(true);
    }

    /** 本地取消或 live sink 断开；不含 DB cancel_requested_at 轮询。 */
    public boolean cancelled() {
        return localCancel.get() || collector.cancelled();
    }

    /** 节点边界检查 DB 的 cancel_requested_at（唯一跨进程取消真相）。 */
    public boolean cancelRequested() {
        if (cancelled()) {
            return true;
        }
        if (store.findRun(run.runId()).map(r -> r.cancelRequestedAt() != null).orElse(false)) {
            localCancel.set(true);
            return true;
        }
        return false;
    }

    public void requireLease() {
        if (leaseLost.get()) {
            throw new RunLeaseLostException(lease.runId(), lease.owner(), lease.epoch());
        }
        leaseGuard.assertHeld();
    }
}
