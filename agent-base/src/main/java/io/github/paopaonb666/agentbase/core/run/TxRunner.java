package io.github.paopaonb666.agentbase.core.run;

import java.util.function.Function;

/**
 * 整事务执行器（W2）：把一次提交包进 {@link RunStore#inTransaction}；
 * MySQL 侧的 1213/1205 整事务重试由 RunStore 实现，本类作为 committer
 * 的统一入口，保证所有写路径同一事务语义。
 */
public final class TxRunner {

    private final RunStore store;

    public TxRunner(RunStore store) {
        this.store = store;
    }

    public <T> T run(Function<RunTx, T> work) {
        return store.inTransaction(work);
    }
}
