package io.github.paopaonb666.agentbase.core.run;

import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.graph.Checkpointer;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.MysqlCheckpointer;
import io.github.paopaonb666.agentbase.extensions.events.Events;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 节点级提交器（W2 v3 §2/§3.2/§7.4）：每次提交在同一事务内完成
 * fencing 校验 + checkpoint + cursor + 事件批 + last_seq + 租约续期。
 * MySQL 后端经 {@link RunTx#connection()} 复用同一连接；内存后端退化为
 * 开发语义（无崩溃恢复承诺）。
 */
public final class RunCommitter {

    private final RunStore store;
    private final TxRunner txRunner;
    private final Checkpointer checkpointer;
    private final RunLease lease;
    private final int leaseSeconds;
    private final int eventsPruneKeep;

    public RunCommitter(RunStore store, Checkpointer checkpointer, RunLease lease,
                        int leaseSeconds) {
        this(store, checkpointer, lease, leaseSeconds, 2000);
    }

    public RunCommitter(RunStore store, Checkpointer checkpointer, RunLease lease,
                        int leaseSeconds, int eventsPruneKeep) {
        this.store = Objects.requireNonNull(store, "store");
        this.txRunner = new TxRunner(store);
        this.checkpointer = checkpointer;
        this.lease = Objects.requireNonNull(lease, "lease");
        this.leaseSeconds = Math.max(1, leaseSeconds);
        this.eventsPruneKeep = Math.max(1, eventsPruneKeep);
    }

    public RunLease lease() {
        return lease;
    }

    /** 提交 #0：写 cursor + run 事件（seq=1）+ 租约续期。 */
    public List<Long> commit0(GraphState state, RunCursor cursor, int attempt) {
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(cursor, "cursor");
        RunCursor.write(state, cursor);
        return txRunner.run(tx -> {
            RunRecord run = requireRunning(tx);
            Instant now = tx.now();
            Map<String, Object> runEvent = new LinkedHashMap<>();
            runEvent.put("type", "run");
            runEvent.put("run_id", run.runId());
            runEvent.put("attempt", Math.max(1, attempt));
            runEvent.put("started_at", now.toString());
            List<RunEventDraft> drafts = List.of(
                    new RunEventDraft("run", Events.dataJson(runEvent)));
            saveCheckpoint(tx, run.threadId(), state);
            List<Long> seqs = tx.appendEvents(run.runId(), lease.owner(), lease.epoch(),
                    Math.max(1, attempt), drafts);
            int pruned = tx.pruneRunEvents(run.runId(), eventsPruneKeep);
            updateLease(tx, run, seqs.isEmpty() ? run.lastSeq() : seqs.get(seqs.size() - 1), now, pruned);
            return seqs;
        });
    }

    /** 节点提交：state 已应用 update，cursor.next 已指向下一节点/END。 */
    public List<Long> commitNode(GraphState state, RunCursor cursor, List<RunEventDraft> drafts) {
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(cursor, "cursor");
        RunCursor.write(state, cursor);
        List<RunEventDraft> safeDrafts = drafts == null ? List.of() : drafts;
        return txRunner.run(tx -> {
            RunRecord run = requireRunning(tx);
            Instant now = tx.now();
            saveCheckpoint(tx, run.threadId(), state);
            List<Long> seqs = safeDrafts.isEmpty()
                    ? List.of()
                    : tx.appendEvents(run.runId(), lease.owner(), lease.epoch(),
                            lease.attempt(), safeDrafts);
            long lastSeq = seqs.isEmpty() ? run.lastSeq() : seqs.get(seqs.size() - 1);
            int pruned = tx.pruneRunEvents(run.runId(), eventsPruneKeep);
            updateLease(tx, run, lastSeq, now, pruned);
            return seqs;
        });
    }

    /** 审批暂停提交：state 已写 pending_approval + cursor.next=resume_node。 */
    public List<Long> commitPause(GraphState state, RunCursor cursor, List<RunEventDraft> drafts) {
        return commitNode(state, cursor, drafts);
    }

    /** 取消提交：剥离悬挂调用后的状态快照（清 cursor），不写节点内容事件。 */
    public void commitCancel(GraphState state) {
        Objects.requireNonNull(state, "state");
        RunCursor.clear(state);
        txRunner.run(tx -> {
            RunRecord run = requireRunning(tx);
            Instant now = tx.now();
            saveCheckpoint(tx, run.threadId(), state);
            updateLease(tx, run, run.lastSeq(), now);
            return null;
        });
    }

    /**
     * 节点边界 steer 注入（v3 §5.4）：同一事务内追加消息 + 置 consumed +
     * checkpoint + step 事件；返回注入条数。live tap 在提交成功后触发。
     */
    public int drainAndCommitSteers(GraphState state, RunEventCollector collector) {
        Objects.requireNonNull(state, "state");
        final int[] injected = {0};
        final Events.StepEvent[] eventHolder = {null};
        txRunner.run(tx -> {
            RunRecord run = requireRunning(tx);
            List<RunSteer> pending = tx.lockPendingSteers(run.runId(),
                    RunService.MAX_PENDING_STEERS);
            if (pending.isEmpty()) {
                return null;
            }
            boolean hasSystem = false;
            for (RunSteer steer : pending) {
                if (RunSteer.KIND_SYSTEM.equals(steer.kind())) {
                    hasSystem = true;
                    state.apply(Map.of(GraphState.MESSAGES, List.of(
                            SystemMessage.from(io.github.paopaonb666.agentbase.core.graph.CompiledGraph
                                    .SYSTEM_REMINDER_PREFIX + steer.content()))));
                } else {
                    state.apply(Map.of(GraphState.MESSAGES, List.of(
                            new UserMessage(steer.content()))));
                }
            }
            Events.StepEvent event = new Events.StepEvent("steer", "completed",
                    "injected_messages=" + pending.size()
                            + (hasSystem ? ";injected_kind=system" : ""));
            List<RunEventDraft> drafts = List.of(new RunEventDraft("step", Events.dataJson(event)));
            saveCheckpoint(tx, run.threadId(), state);
            List<Long> ids = new ArrayList<>(pending.size());
            for (RunSteer steer : pending) {
                ids.add(steer.id());
            }
            tx.markSteersConsumed(ids);
            Instant now = tx.now();
            List<Long> seqs = tx.appendEvents(run.runId(), lease.owner(), lease.epoch(),
                    lease.attempt(), drafts);
            long lastSeq = seqs.isEmpty() ? run.lastSeq() : seqs.get(seqs.size() - 1);
            int pruned = tx.pruneRunEvents(run.runId(), eventsPruneKeep);
            updateLease(tx, run, lastSeq, now, pruned);
            injected[0] = pending.size();
            eventHolder[0] = event;
            return null;
        });
        if (injected[0] > 0 && collector != null) {
            collector.liveOnly(eventHolder[0]);
        }
        return injected[0];
    }

    private RunRecord requireRunning(RunTx tx) {
        RunRecord run = tx.lockRun(lease.runId());
        if (run == null || run.status() != RunStatus.RUNNING
                || !Objects.equals(run.leaseOwner(), lease.owner())
                || run.leaseEpoch() != lease.epoch()) {
            throw new RunLeaseLostException(lease.runId(), lease.owner(), lease.epoch());
        }
        if (tx.isThreadDeleted(run.threadId())) {
            throw new RunLeaseLostException(lease.runId(), lease.owner(), lease.epoch());
        }
        return run;
    }

    private void saveCheckpoint(RunTx tx, String threadId, GraphState state) {
        if (checkpointer == null) {
            return;
        }
        GraphState snapshot = state.copy();
        if (tx.connection() != null && checkpointer instanceof MysqlCheckpointer mysql) {
            mysql.save(tx.connection(), threadId, snapshot);
        } else {
            checkpointer.put(threadId, snapshot);
        }
    }

    private void updateLease(RunTx tx, RunRecord run, long lastSeq, Instant now) {
        updateLease(tx, run, lastSeq, now, 0);
    }

    private void updateLease(RunTx tx, RunRecord run, long lastSeq, Instant now, int prunedBefore) {
        RunRecord.Builder builder = RunRecord.builder(run)
                .leaseExpiresAt(now.plusSeconds(leaseSeconds))
                .heartbeatAt(now)
                .lastSeq(lastSeq);
        if (prunedBefore > run.eventsPrunedBeforeSeq()) {
            builder.eventsPrunedBeforeSeq(prunedBefore);
        }
        tx.updateRun(builder.build());
    }
}
