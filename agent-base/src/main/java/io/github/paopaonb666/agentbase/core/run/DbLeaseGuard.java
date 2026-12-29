package io.github.paopaonb666.agentbase.core.run;

/**
 * DB 租约栅栏实现：一条短查询确认 run 仍由本 lease 持有且未过期；
 * 查询失败按"无法确认"处理（中止，不调用工具）。
 */
public final class DbLeaseGuard implements LeaseGuard {

    private final RunStore store;
    private final RunLease lease;

    public DbLeaseGuard(RunStore store, RunLease lease) {
        this.store = store;
        this.lease = lease;
    }

    @Override
    public void assertHeld() {
        try {
            if (store.isLeaseHeld(lease)) {
                return;
            }
        } catch (RuntimeException e) {
            throw new RunLeaseLostException(lease.runId(), lease.owner(), lease.epoch());
        }
        throw new RunLeaseLostException(lease.runId(), lease.owner(), lease.epoch());
    }
}
