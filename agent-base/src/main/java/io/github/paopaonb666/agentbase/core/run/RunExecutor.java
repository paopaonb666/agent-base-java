package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.EventSink;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.RunConfig;
import io.github.paopaonb666.agentbase.extensions.events.Events;

import java.util.Objects;

/**
 * 顶层 Run 执行器（W2 v3 §4.2）：claim 后启动心跳 → Load/执行/节点提交
 * （CompiledGraph + RunExecutionContext）→ finish 事务（含 UsageLedger
 * 原子落库）→ Finalizer。inline 模式由调用线程直接执行；queue 模式由
 * W3 worker 调用同一入口。
 */
public final class RunExecutor {

    private final RunStore store;
    private final RunService service;
    private final Settings settings;
    private final RunFinalizer finalizer;

    public RunExecutor(RunStore store, RunService service, Settings settings,
                       RunFinalizer finalizer) {
        this.store = Objects.requireNonNull(store, "store");
        this.service = Objects.requireNonNull(service, "service");
        this.settings = settings == null ? new Settings() : settings;
        this.finalizer = finalizer;
    }

    public RunExecutor(RunStore store, RunService service, Settings settings) {
        this(store, service, settings, null);
    }

    /**
     * 执行一个已 claim 的 run。租约丢失（心跳 0 行/本地临界/工具栅栏）
     * 时抛 {@link RunLeaseLostException} 且不写 finish；其余终态由 finish
     * 事务原子落库。
     */
    public RunRecord execute(RunClaim claim, CompiledGraph graph, GraphState input,
                             int recursionLimit, EventSink liveTap) {
        Objects.requireNonNull(claim, "claim");
        Objects.requireNonNull(graph, "graph");
        RunRecord run = claim.run();
        RunLease lease = claim.lease();
        RunEventCollector collector = new RunEventCollector(liveTap);
        UsageLedger ledger = new UsageLedger();
        RunCommitter committer = new RunCommitter(store, graph.checkpointer(), lease,
                settings.run.leaseSeconds, settings.run.eventsPruneKeep);
        LeaseGuard guard = new DbLeaseGuard(store, lease);
        RunExecutionContext execCtx = new RunExecutionContext(run, lease, committer, collector,
                ledger, store, guard);
        HeartbeatLoop heartbeat = new HeartbeatLoop(store, lease, settings.run.leaseSeconds,
                settings.run.heartbeatSeconds, execCtx::abortLeaseLost,
                execCtx::abortLeaseLost);
        LeaseGuard.bind(guard);
        heartbeat.start();
        try {
            RunConfig config = new RunConfig(run.threadId(), run.userId(), recursionLimit, null,
                    run.tenantId(), run.parentRunId(), run.rootRunId(), run.agentId(),
                    java.util.Set.of(), 0L);
            CompiledGraph.RunOutcome outcome = graph.streamWithTermination(input, config,
                    collector, execCtx);
            if (execCtx.leaseLost()) {
                throw new RunLeaseLostException(lease.runId(), lease.owner(), lease.epoch());
            }
            Events.RunTermination termination = outcome.termination() == null
                    ? Events.RunTermination.INTERNAL_ERROR : outcome.termination();
            String message = outcome.error() == null ? null : outcome.error().getMessage();
            RunRecord finished = service.finish(lease, termination, outcome.error(), message,
                    ledger);
            ledger.clear();
            if (finalizer != null) {
                finalizer.finalizeRun(run.runId());
            }
            return finished;
        } catch (RunCursorNodeRemovedException e) {
            RunRecord failed = service.fail(lease, RunErrorCode.CURSOR_NODE_REMOVED,
                    e.getMessage());
            ledger.clear();
            if (finalizer != null) {
                finalizer.finalizeRun(run.runId());
            }
            return failed;
        } finally {
            heartbeat.close();
            LeaseGuard.unbind();
        }
    }
}
