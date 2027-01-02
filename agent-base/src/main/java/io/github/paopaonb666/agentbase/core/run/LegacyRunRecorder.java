package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.llm.UsageContext;
import io.github.paopaonb666.agentbase.core.security.TenantContext;
import io.github.paopaonb666.agentbase.extensions.events.Events;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 旧对话流（/v1/agents/{module}/invoke、/resume、/continue）的 run 账本桥接：
 * 在保留旧执行路径（0.5.0 图运行时）的同时落一条真实 runs 记录与 run_inputs
 * 快照，并在 SSE 收口时写入 run_events / usage_records，使旧路径产生的轮次
 * 也能被 /v1/runs 查询、回放、诊断与分叉。
 *
 * <p>该记录不写 outbox（旧路径始终在 app 进程内执行，与 RUN_EXECUTION_MODE
 * 无关），因此不会产生无人消费的队列消息。终态直接置 finalized_at，避免
 * 维护线程重复执行新引擎的 Finalizer 钩子。
 */
public final class LegacyRunRecorder {

    private final RunStore store;
    private final RunRecord run;
    private final RunLease lease;
    private final UsageLedger ledger = new UsageLedger();
    private final AtomicBoolean completed = new AtomicBoolean(false);

    private LegacyRunRecorder(RunStore store, RunRecord run, RunLease lease) {
        this.store = Objects.requireNonNull(store, "store");
        this.run = Objects.requireNonNull(run, "run");
        this.lease = Objects.requireNonNull(lease, "lease");
    }

    public static LegacyRunRecorder start(RunStore store, Settings settings, String userId, String module,
                                          String graphModule, String fullThreadId, String mode, String profile,
                                          RunKind kind, String resumeOf, String message,
                                          List<String> attachments, String parentNodeId, boolean regenerate) {
        if (store == null) {
            return null;
        }
        String runId = RunIds.newRunId();
        String tenantId = TenantContext.current().tenantId();
        RunInput input = new RunInput(runId, message, attachments, parentNodeId, regenerate);
        store.inTransaction(tx -> {
            if (resumeOf != null && !resumeOf.isBlank()) {
                RunRecord previous = tx.lockRun(resumeOf);
                if (previous != null && previous.status() == RunStatus.PAUSED) {
                    Instant now = tx.now();
                    previous.status().assertTransitionTo(RunStatus.RESUMED);
                    tx.updateRun(RunRecord.builder(previous)
                            .status(RunStatus.RESUMED)
                            .outcome("resumed")
                            .consumedByRunId(runId)
                            .endedAt(now)
                            .leaseOwner(null)
                            .leaseExpiresAt(null)
                            .build());
                }
            }
            tx.insertRun(new RunInsert(runId, userId, module, graphModule, fullThreadId,
                    kind == null ? RunKind.INVOKE : kind, mode, profile, resumeOf, null,
                    tenantId, "", "", ""));
            tx.insertRunInput(input);
            return null;
        });
        RunService service = new RunService(store, settings);
        RunClaim claim = service.claim(runId, "legacy-" + UUID.randomUUID());
        if (claim == null) {
            throw new IllegalStateException("legacy run claim 失败: " + runId);
        }
        return new LegacyRunRecorder(store, claim.run(), claim.lease());
    }

    public String runId() {
        return run.runId();
    }

    public RunLease lease() {
        return lease;
    }

    public UsageContext.Attribution attribution() {
        return new UsageContext.Attribution(run.runId(), run.userId(), run.module(), run.threadId(),
                "run", Math.max(1, run.attempt()), ledger::record);
    }

    /**
     * 收口：追加 run 首事件与本次 SSE 事件、落用量、按终止标注更新 run 状态。
     * 幂等（只生效一次）；调用方负责吞掉异常避免影响 SSE 收尾。
     */
    public boolean complete(Events.RunTermination termination, Throwable error,
                            List<RunEventDraft> events) {
        if (!completed.compareAndSet(false, true)) {
            return false;
        }
        try {
            Events.RunTermination term = termination == null
                    ? Events.RunTermination.INTERNAL_ERROR : termination;
            store.inTransaction(tx -> {
                RunRecord current = tx.lockRun(run.runId());
                if (current == null || current.status() != RunStatus.RUNNING) {
                    return null;
                }
                List<RunEventDraft> drafts = new ArrayList<>();
                if (current.lastSeq() == 0) {
                    Map<String, Object> runEvent = new LinkedHashMap<>();
                    runEvent.put("type", "run");
                    runEvent.put("run_id", current.runId());
                    runEvent.put("attempt", Math.max(1, current.attempt()));
                    runEvent.put("started_at", current.startedAt() == null
                            ? tx.now().toString() : current.startedAt().toString());
                    drafts.add(new RunEventDraft("run", Events.dataJson(runEvent)));
                }
                if (events != null) {
                    drafts.addAll(events);
                }
                if (!drafts.isEmpty()) {
                    tx.appendEvents(current.runId(), lease.owner(), lease.epoch(),
                            Math.max(1, current.attempt()), drafts);
                }
                RunRecord fresh = tx.findRun(current.runId());
                if (fresh == null) {
                    return null;
                }
                List<UsageRecordDraft> usage = ledger.snapshot();
                int prompt = 0;
                int completion = 0;
                int calls = 0;
                if (!usage.isEmpty()) {
                    List<UsageRecordDraft> rows = new ArrayList<>(usage.size());
                    for (UsageRecordDraft d : usage) {
                        rows.add(new UsageRecordDraft(
                                d.runId() == null ? fresh.runId() : d.runId(),
                                d.userId() == null ? fresh.userId() : d.userId(),
                                d.module() == null ? fresh.module() : d.module(),
                                d.threadId() == null ? fresh.threadId() : d.threadId(),
                                d.source(), d.profile(), d.model(), d.promptTokens(),
                                d.completionTokens(), d.totalTokens(), d.durationMs(), d.ok(),
                                d.fallbackIndex(), d.errorKind(),
                                d.attempt() > 0 ? d.attempt() : Math.max(1, fresh.attempt())));
                        prompt += d.promptTokens();
                        completion += d.completionTokens();
                        calls++;
                    }
                    tx.insertUsageRecords(rows);
                }
                Instant now = tx.now();
                String message = error == null ? null
                        : (error.getMessage() == null ? error.toString() : error.getMessage());
                RunRecord.Builder b = RunRecord.builder(fresh)
                        .leaseOwner(null)
                        .leaseExpiresAt(null)
                        .promptTokens(fresh.promptTokens() + prompt)
                        .completionTokens(fresh.completionTokens() + completion)
                        .llmCalls(fresh.llmCalls() + calls);
                switch (term) {
                    case DONE -> {
                        fresh.status().assertTransitionTo(RunStatus.SUCCEEDED);
                        b.status(RunStatus.SUCCEEDED).outcome("done")
                                .errorCode(null).errorMessage(null)
                                .endedAt(now).finalizedAt(now);
                    }
                    case PARTIAL -> {
                        fresh.status().assertTransitionTo(RunStatus.SUCCEEDED);
                        b.status(RunStatus.SUCCEEDED).outcome("partial")
                                .errorCode(null).errorMessage(null)
                                .endedAt(now).finalizedAt(now);
                    }
                    case PAUSED -> {
                        fresh.status().assertTransitionTo(RunStatus.PAUSED);
                        b.status(RunStatus.PAUSED).outcome("paused")
                                .errorCode(null).errorMessage(null)
                                .endedAt(null).finalizedAt(null);
                    }
                    case CANCELLED -> {
                        fresh.status().assertTransitionTo(RunStatus.CANCELLED);
                        b.status(RunStatus.CANCELLED).outcome("cancelled")
                                .errorCode(null).errorMessage(RunTexts.truncateErrorMessage(message))
                                .endedAt(now).finalizedAt(now);
                    }
                    case RECURSION_LIMIT -> {
                        fresh.status().assertTransitionTo(RunStatus.FAILED);
                        b.status(RunStatus.FAILED).outcome("recursion_limit")
                                .errorCode(RunErrorCode.RECURSION_LIMIT.wire())
                                .errorMessage(RunTexts.truncateErrorMessage(message))
                                .endedAt(now).finalizedAt(now);
                    }
                    case THREAD_BUSY -> {
                        fresh.status().assertTransitionTo(RunStatus.FAILED);
                        b.status(RunStatus.FAILED).outcome("thread_busy")
                                .errorCode(RunErrorCode.THREAD_BUSY.wire())
                                .errorMessage(RunTexts.truncateErrorMessage(message))
                                .endedAt(now).finalizedAt(now);
                    }
                    case FAILED -> {
                        fresh.status().assertTransitionTo(RunStatus.FAILED);
                        b.status(RunStatus.FAILED).outcome("failed")
                                .errorCode(RunErrorCode.RUN_FAILED.wire())
                                .errorMessage(RunTexts.truncateErrorMessage(message))
                                .endedAt(now).finalizedAt(now);
                    }
                    default -> {
                        fresh.status().assertTransitionTo(RunStatus.FAILED);
                        b.status(RunStatus.FAILED).outcome(RunErrorCode.INTERNAL_ERROR.wire())
                                .errorCode(RunErrorCode.INTERNAL_ERROR.wire())
                                .errorMessage(RunTexts.truncateErrorMessage(message))
                                .endedAt(now).finalizedAt(now);
                    }
                }
                tx.updateRun(b.build());
                return null;
            });
            return true;
        } finally {
            ledger.clear();
        }
    }
}
