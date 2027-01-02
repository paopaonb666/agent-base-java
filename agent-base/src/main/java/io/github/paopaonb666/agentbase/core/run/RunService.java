package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.extensions.events.Events;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Run 控制平面服务（W1 冻结接口，v2 §3/§5.3/§7.1）：create / claim / finish /
 * cancel / resume / steer 的 CAS 与事务编排。
 *
 * <ul>
 *   <li><b>I1 线程独占</b>：create/resume 在事务内先锁 {@code user_run_guards}
 *       用户行、再锁 {@code thread_index} 行，然后查该线程 occupying run；
 *       命中抛 {@link RunConflictException}(reason=thread_busy)。</li>
 *   <li><b>用户配额门</b>：create 在用户 guard 行锁内统计 occupying run，
 *       达到 {@code RUN_MAX_ACTIVE_PER_USER} 抛
 *       {@link RunQuotaExceededException}(reason=rate_limited)；resume
 *       paused→resumed 一增一减净不变，仍在该锁内完成但不拒绝。</li>
 *   <li><b>I2 fencing</b>：claim 以 queued 状态 + attempt &lt; max 为条件；
 *       finish 必须携带与行一致的 lease owner/epoch，否则
 *       {@link RunLeaseLostException} 且零写入。</li>
 * </ul>
 */
public final class RunService {

    public static final int MAX_PENDING_STEERS = 16;

    private final RunStore store;
    private final Settings settings;

    public RunService(RunStore store, Settings settings) {
        this.store = Objects.requireNonNull(store, "store");
        this.settings = settings == null ? new Settings() : settings;
    }

    public RunStore store() {
        return store;
    }

    public Optional<RunRecord> findRun(String runId) {
        return store.findRun(runId);
    }

    // ── create ──────────────────────────────────────────────────────

    /**
     * 创建 queued run（同事务写 runs + dispatch_seq+1 + run.execute outbox）。
     * 锁顺序固定为：user_run_guards → thread_index → occupying runs
     * （FOR UPDATE 读最新已提交行），避免与 resume/finish 死锁。
     */
    public RunRecord createRun(NewRunRequest request) {
        return createRun(request, null);
    }

    /**
     * 创建 queued run 并同事务保存输入快照（W4 {@code POST /v1/runs}）。
     * {@code input} 为 null 时与 {@link #createRun(NewRunRequest)} 等价。
     */
    public RunRecord createRun(NewRunRequest request, RunInput input) {
        RunRecord created = createRunInternal(request, input);
        audit("run.create", created.tenantId(), created.userId(), created.runId(),
                "{\"module\":\"" + created.module() + "\",\"kind\":\"" + created.kind() + "\"}");
        return created;
    }

    private RunRecord createRunInternal(NewRunRequest request, RunInput input) {
        Objects.requireNonNull(request, "request");
        if (input != null && !input.runId().equals(request.runId())) {
            throw new IllegalArgumentException("RunInput.runId 与请求不一致: "
                    + input.runId() + " != " + request.runId());
        }
        return store.inTransaction(tx -> {
            tx.lockUserGuard(request.userId());
            tx.lockThreadIndex(request.threadId());
            List<RunRecord> threadOccupying = tx.listOccupyingRunsByThread(request.threadId());
            if (!threadOccupying.isEmpty()) {
                RunRecord blocker = threadOccupying.get(0);
                throw new RunConflictException("thread_busy",
                        "线程已有 occupying run: " + blocker.runId() + " ("
                                + blocker.status().wire() + ")，请先 resume 或 cancel",
                        blocker.runId(), blocker.status());
            }
            int maxActive = settings.run.maxActivePerUser;
            if (maxActive > 0) {
                List<RunRecord> userOccupying = tx.listOccupyingRunsByUser(request.userId());
                if (userOccupying.size() >= maxActive) {
                    throw new RunQuotaExceededException("rate_limited",
                            "每用户 occupying run 已达上限 " + maxActive,
                            userOccupying.size(), maxActive);
                }
            }
            String tenant = request.tenantId();
            String currentTenant = io.github.paopaonb666.agentbase.core.security.TenantContext.current().tenantId();
            if (tenant == null || tenant.isBlank()
                    || ("default".equals(tenant) && currentTenant != null && !currentTenant.isBlank()
                    && !"default".equals(currentTenant))) {
                tenant = currentTenant == null || currentTenant.isBlank() ? "default" : currentTenant;
            }
            tx.insertRun(new RunInsert(request.runId(), request.userId(), request.module(),
                    request.graphModule(), request.threadId(), request.kind(), request.mode(),
                    request.profile(), null, request.turnNodeId(), tenant,
                    request.parentRunId(), request.rootRunId(), request.agentId()));
            if (input != null) {
                tx.insertRunInput(input);
            }
            RunDispatch.enqueue(tx, request.runId(), 0L);
            return tx.findRun(request.runId());
        });
    }

    // ── claim ───────────────────────────────────────────────────────

    /**
     * claim CAS（queued → running）：attempt+1、lease_epoch+1、lease_owner=owner、
     * lease_expires_at = NOW(6)+leaseSeconds、started_at=COALESCE(started_at, NOW(6))。
     * 状态不是 queued 或 attempt 已达 max 时返回 null（不产生副作用）。
     */
    public RunClaim claim(String runId, String owner) {
        if (owner == null || owner.isEmpty()) {
            throw new IllegalArgumentException("lease owner 不能为空");
        }
        return store.inTransaction(tx -> {
            RunRecord run = tx.lockRun(runId);
            if (run == null || run.status() != RunStatus.QUEUED) {
                return null;
            }
            if (run.attempt() >= settings.run.maxAttempts) {
                return null;
            }
            RunStatus.QUEUED.assertTransitionTo(RunStatus.RUNNING);
            Instant now = tx.now();
            int attempt = run.attempt() + 1;
            long epoch = run.leaseEpoch() + 1;
            Instant expiresAt = now.plusSeconds(settings.run.leaseSeconds);
            RunRecord updated = RunRecord.builder(run)
                    .status(RunStatus.RUNNING)
                    .attempt(attempt)
                    .leaseOwner(owner)
                    .leaseEpoch(epoch)
                    .leaseExpiresAt(expiresAt)
                    .heartbeatAt(now)
                    .startedAt(run.startedAt() == null ? now : run.startedAt())
                    .queuedAt(null)
                    .build();
            tx.updateRun(updated);
            RunRecord fresh = tx.findRun(runId);
            RunLease lease = new RunLease(runId, owner, epoch, attempt, expiresAt);
            return new RunClaim(fresh, lease);
        });
    }

    // ── finish ──────────────────────────────────────────────────────

    /** finish（无 cause；INTERNAL_ERROR 按 internal_error 处理）。 */
    public RunRecord finish(RunLease lease, Events.RunTermination termination,
                            String errorMessage) {
        return finish(lease, termination, null, errorMessage, null);
    }

    /** finish（无 UsageLedger；兼容 W1 调用方）。 */
    public RunRecord finish(RunLease lease, Events.RunTermination termination,
                            Throwable cause, String errorMessage) {
        return finish(lease, termination, cause, errorMessage, null);
    }

    /**
     * fencing finish（v2 §3.2 映射表 + v3 §5.3 THREAD_BUSY 防御性映射 +
     * v3 §7.4 计量原子落库）：校验 lease owner/epoch + running；按
     * termination 计算下一状态/outcome/error_code/ended_at；同一事务写入
     * ledger 的 usage_records 并累加 runs 汇总；终态写 error/done 事件；
     * 可重试且 attempt 未耗尽、THREAD_BUSY 未超限时回 queued 并经
     * {@link RunDispatch#enqueue(RunTx, String, long)} 入队；终态清空 lease
     * （lease_epoch 保持单调）。返回更新后的 run 快照。
     */
    public RunRecord finish(RunLease lease, Events.RunTermination termination,
                            Throwable cause, String errorMessage, UsageLedger ledger) {
        Objects.requireNonNull(lease, "lease");
        Objects.requireNonNull(termination, "termination");
        return store.inTransaction(tx -> {
            RunRecord run = tx.lockRun(lease.runId());
            if (run == null || run.status() != RunStatus.RUNNING
                    || !Objects.equals(run.leaseOwner(), lease.owner())
                    || run.leaseEpoch() != lease.epoch()) {
                throw new RunLeaseLostException(lease.runId(), lease.owner(), lease.epoch());
            }
            Instant now = tx.now();
            RunRecord.Builder b = RunRecord.builder(run)
                    .leaseOwner(null)
                    .leaseExpiresAt(null);
            boolean enqueue = false;
            long delaySeconds = 0L;
            String message = RunTexts.truncateErrorMessage(errorMessage);
            switch (termination) {
                case DONE -> {
                    RunStatus.RUNNING.assertTransitionTo(RunStatus.SUCCEEDED);
                    b.status(RunStatus.SUCCEEDED).outcome("done").errorCode(null)
                            .errorMessage(null).endedAt(now);
                }
                case PARTIAL -> {
                    RunStatus.RUNNING.assertTransitionTo(RunStatus.SUCCEEDED);
                    b.status(RunStatus.SUCCEEDED).outcome("partial").errorCode(null)
                            .errorMessage(null).endedAt(now);
                }
                case PAUSED -> {
                    RunStatus.RUNNING.assertTransitionTo(RunStatus.PAUSED);
                    b.status(RunStatus.PAUSED).outcome("paused").errorCode(null)
                            .errorMessage(null).endedAt(null);
                }
                case CANCELLED -> {
                    RunStatus.RUNNING.assertTransitionTo(RunStatus.CANCELLED);
                    b.status(RunStatus.CANCELLED).outcome("cancelled").errorCode(null)
                            .errorMessage(null).endedAt(now);
                }
                case RECURSION_LIMIT -> {
                    RunStatus.RUNNING.assertTransitionTo(RunStatus.FAILED);
                    b.status(RunStatus.FAILED).outcome("recursion_limit")
                            .errorCode(RunErrorCode.RECURSION_LIMIT.wire())
                            .errorMessage(message).endedAt(now);
                }
                case THREAD_BUSY -> {
                    int busyRetries = run.busyRetries() + 1;
                    int attemptAfter = Math.max(run.attempt() - 1, 0);
                    b.attempt(attemptAfter).busyRetries(busyRetries);
                    if (busyRetries >= settings.run.busyMaxRetries) {
                        RunStatus.RUNNING.assertTransitionTo(RunStatus.FAILED);
                        b.status(RunStatus.FAILED).outcome("failed")
                                .errorCode(RunErrorCode.THREAD_BUSY.wire())
                                .errorMessage(message).endedAt(now);
                    } else {
                        RunStatus.RUNNING.assertTransitionTo(RunStatus.QUEUED);
                        b.status(RunStatus.QUEUED).outcome(null).errorCode(null)
                                .errorMessage(null).queuedAt(now).endedAt(null);
                        enqueue = true;
                        delaySeconds = settings.run.busyRetrySeconds;
                    }
                }
                case FAILED -> {
                    boolean retry = run.attempt() < settings.run.maxAttempts;
                    if (retry) {
                        RunStatus.RUNNING.assertTransitionTo(RunStatus.QUEUED);
                        b.status(RunStatus.QUEUED).outcome("failed")
                                .errorCode(RunErrorCode.RUN_FAILED.wire())
                                .errorMessage(message).queuedAt(now).endedAt(null);
                        enqueue = true;
                    } else {
                        RunStatus.RUNNING.assertTransitionTo(RunStatus.FAILED);
                        b.status(RunStatus.FAILED).outcome("failed")
                                .errorCode(RunErrorCode.RUN_FAILED.wire())
                                .errorMessage(message).endedAt(now);
                    }
                }
                case INTERNAL_ERROR -> {
                    RunErrorCode code = RunErrorClassifier.classify(cause);
                    boolean retry = RunErrorClassifier.retryable(code)
                            && run.attempt() < settings.run.maxAttempts;
                    if (retry) {
                        RunStatus.RUNNING.assertTransitionTo(RunStatus.QUEUED);
                        b.status(RunStatus.QUEUED).outcome(code.wire())
                                .errorCode(code.wire()).errorMessage(message)
                                .queuedAt(now).endedAt(null);
                        enqueue = true;
                    } else {
                        RunStatus.RUNNING.assertTransitionTo(RunStatus.FAILED);
                        b.status(RunStatus.FAILED).outcome(code.wire())
                                .errorCode(code.wire()).errorMessage(message).endedAt(now);
                    }
                }
                default -> throw new RunStateError("未覆盖的 termination: " + termination);
            }
            // v3 §7.4：ledger 计量与状态迁移同事务原子落库；汇总只增不减。
            int ledgerPrompt = 0;
            int ledgerCompletion = 0;
            int ledgerCalls = 0;
            if (ledger != null) {
                List<UsageRecordDraft> snapshot = ledger.snapshot();
                if (!snapshot.isEmpty()) {
                    List<UsageRecordDraft> rows = new java.util.ArrayList<>(snapshot.size());
                    for (UsageRecordDraft draft : snapshot) {
                        int attempt = draft.attempt() > 0 ? draft.attempt() : run.attempt();
                        rows.add(new UsageRecordDraft(draft.runId() == null ? run.runId() : draft.runId(),
                                draft.userId() == null ? run.userId() : draft.userId(),
                                draft.module() == null ? run.module() : draft.module(),
                                draft.threadId() == null ? run.threadId() : draft.threadId(),
                                draft.source(), draft.profile(), draft.model(),
                                draft.promptTokens(), draft.completionTokens(), draft.totalTokens(),
                                draft.durationMs(), draft.ok(), draft.fallbackIndex(),
                                draft.errorKind(), attempt));
                        ledgerPrompt += draft.promptTokens();
                        ledgerCompletion += draft.completionTokens();
                        ledgerCalls++;
                    }
                    tx.insertUsageRecords(rows);
                    b.promptTokens(run.promptTokens() + ledgerPrompt)
                            .completionTokens(run.completionTokens() + ledgerCompletion)
                            .llmCalls(run.llmCalls() + ledgerCalls);
                }
            }
            RunRecord updated = b.build();
            List<RunEventDraft> terminal = terminalEvents(run, updated, termination, message);
            if (!terminal.isEmpty()) {
                List<Long> seqs = tx.appendEvents(lease.runId(), lease.owner(), lease.epoch(),
                        run.attempt(), terminal);
                if (!seqs.isEmpty()) {
                    updated = RunRecord.builder(updated).lastSeq(seqs.get(seqs.size() - 1)).build();
                }
            }
            int pruned = tx.pruneRunEvents(lease.runId(), settings.run.eventsPruneKeep);
            if (pruned > updated.eventsPrunedBeforeSeq()) {
                updated = RunRecord.builder(updated).eventsPrunedBeforeSeq(pruned).build();
            }
            tx.updateRun(updated);
            if (enqueue) {
                RunDispatch.enqueue(tx, lease.runId(), delaySeconds);
            }
            return tx.findRun(lease.runId());
        });
    }

    /** 不可重试的强制错误码终态（W2 cursor_node_removed 等）。 */
    public RunRecord fail(RunLease lease, RunErrorCode code, String errorMessage) {
        Objects.requireNonNull(lease, "lease");
        Objects.requireNonNull(code, "code");
        return store.inTransaction(tx -> {
            RunRecord run = tx.lockRun(lease.runId());
            if (run == null || run.status() != RunStatus.RUNNING
                    || !Objects.equals(run.leaseOwner(), lease.owner())
                    || run.leaseEpoch() != lease.epoch()) {
                throw new RunLeaseLostException(lease.runId(), lease.owner(), lease.epoch());
            }
            Instant now = tx.now();
            String message = RunTexts.truncateErrorMessage(errorMessage);
            RunStatus.RUNNING.assertTransitionTo(RunStatus.FAILED);
            RunRecord updated = RunRecord.builder(run)
                    .status(RunStatus.FAILED)
                    .outcome(code.wire())
                    .errorCode(code.wire())
                    .errorMessage(message)
                    .endedAt(now)
                    .leaseOwner(null)
                    .leaseExpiresAt(null)
                    .build();
            List<RunEventDraft> terminal = terminalEvents(run, updated,
                    Events.RunTermination.INTERNAL_ERROR, message);
            if (!terminal.isEmpty()) {
                List<Long> seqs = tx.appendEvents(lease.runId(), lease.owner(), lease.epoch(),
                        run.attempt(), terminal);
                if (!seqs.isEmpty()) {
                    updated = RunRecord.builder(updated).lastSeq(seqs.get(seqs.size() - 1)).build();
                }
            }
            int pruned = tx.pruneRunEvents(lease.runId(), settings.run.eventsPruneKeep);
            if (pruned > updated.eventsPrunedBeforeSeq()) {
                updated = RunRecord.builder(updated).eventsPrunedBeforeSeq(pruned).build();
            }
            tx.updateRun(updated);
            return tx.findRun(lease.runId());
        });
    }

    /**
     * 终态事件（v2 §6.1）：失败先 error 再 done；成功/取消仅 done；
     * 非终态（paused/重排 queued）不写终态事件。
     */
    private static List<RunEventDraft> terminalEvents(RunRecord before, RunRecord after,
                                                      Events.RunTermination termination,
                                                      String message) {
        if (!after.status().isTerminal()) {
            return List.of();
        }
        List<RunEventDraft> out = new java.util.ArrayList<>(2);
        if (after.status() == RunStatus.FAILED || after.status() == RunStatus.CANCELLED) {
            String text = message != null && !message.isEmpty()
                    ? message : (after.errorCode() == null ? after.outcome() : after.errorCode());
            String code = after.errorCode();
            out.add(new RunEventDraft("error",
                    Events.dataJson(new Events.ErrorEvent(text, code, after.runId()))));
        }
        out.add(new RunEventDraft("done",
                Events.dataJson(new Events.DoneEvent(after.threadId(), termination, after.runId()))));
        return out;
    }

    // ── cancel ──────────────────────────────────────────────────────

    /** 系统/后台取消（不做属主校验；W4 路由用带 userId 的重载）。 */
    public RunRecord cancel(String runId) {
        return cancelInternal(runId, null);
    }

    /** 带属主校验的取消：非属主按不存在掩蔽（RunNotFoundException）。 */
    public RunRecord cancel(String runId, String actorUserId) {
        return cancelInternal(runId, Objects.requireNonNull(actorUserId, "actorUserId"));
    }

    private RunRecord cancelInternal(String runId, String actorUserId) {
        RunRecord cancelled = doCancel(runId, actorUserId);
        audit("run.cancel", cancelled.tenantId(), actorUserId == null ? "system" : actorUserId,
                cancelled.runId(), "{\"status\":\"" + cancelled.status().wire() + "\"}");
        try {
            for (RunRecord child : store.listRunsByParent(cancelled.runId())) {
                if (child.status() == RunStatus.QUEUED || child.status() == RunStatus.RUNNING
                        || child.status() == RunStatus.PAUSED || child.status() == RunStatus.INTERRUPTED) {
                    try {
                        cancelInternal(child.runId(), actorUserId);
                    } catch (RuntimeException ignored) {
                    }
                }
            }
        } catch (RuntimeException ignored) {
        }
        return cancelled;
    }

    private RunRecord doCancel(String runId, String actorUserId) {
        return store.inTransaction(tx -> {
            RunRecord run = tx.lockRun(runId);
            if (run == null || (actorUserId != null && !actorUserId.equals(run.userId()))) {
                throw new RunNotFoundException(runId);
            }
            Instant now = tx.now();
            switch (run.status()) {
                case CANCELLED -> {
                    return run;
                }
                case SUCCEEDED, FAILED, RESUMED -> throw new RunConflictException(
                        "run_conflict", "终态 run 不可取消: " + run.status().wire());
                case PAUSED -> {
                    if (run.consumedByRunId() != null) {
                        throw new RunConflictException("run_conflict", "paused run 已被消费");
                    }
                    run.status().assertTransitionTo(RunStatus.CANCELLED);
                    RunRecord updated = RunRecord.builder(run)
                            .status(RunStatus.CANCELLED)
                            .cancelRequestedAt(run.cancelRequestedAt() == null
                                    ? now : run.cancelRequestedAt())
                            .endedAt(now)
                            .outcome("cancelled")
                            .errorCode(null)
                            .errorMessage(null)
                            .leaseOwner(null)
                            .leaseExpiresAt(null)
                            .build();
                    tx.updateRun(updated);
                    return tx.findRun(runId);
                }
                case QUEUED, INTERRUPTED -> {
                    run.status().assertTransitionTo(RunStatus.CANCELLED);
                    RunRecord updated = RunRecord.builder(run)
                            .status(RunStatus.CANCELLED)
                            .cancelRequestedAt(run.cancelRequestedAt() == null
                                    ? now : run.cancelRequestedAt())
                            .endedAt(now)
                            .outcome("cancelled")
                            .errorCode(null)
                            .errorMessage(null)
                            .leaseOwner(null)
                            .leaseExpiresAt(null)
                            .build();
                    tx.updateRun(updated);
                    return tx.findRun(runId);
                }
                case RUNNING -> {
                    if (run.cancelRequestedAt() != null) {
                        return run;
                    }
                    RunRecord updated = RunRecord.builder(run)
                            .cancelRequestedAt(now)
                            .build();
                    tx.updateRun(updated);
                    return tx.findRun(runId);
                }
                default -> throw new RunStateError("未覆盖的 status: " + run.status());
            }
        });
    }

    // ── resume ──────────────────────────────────────────────────────

    /** 系统/后台 resume（不做属主校验）。 */
    public ResumeResult resume(String runId) {
        return resumeInternal(runId, null);
    }

    /** 带属主校验的 resume：非属主按不存在掩蔽。 */
    public ResumeResult resume(String runId, String actorUserId) {
        return resumeInternal(runId, Objects.requireNonNull(actorUserId, "actorUserId"));
    }

    private ResumeResult resumeInternal(String runId, String actorUserId) {
        ResumeResult result = doResume(runId, actorUserId);
        audit("run.resume", result.run().tenantId(), actorUserId == null ? "system" : actorUserId,
                runId, "{\"status\":\"" + result.run().status().wire()
                        + "\",\"new_run_id\":\"" + result.run().runId() + "\"}");
        return result;
    }

    private ResumeResult doResume(String runId, String actorUserId) {
        return store.inTransaction(tx -> {
            RunRecord pre = tx.findRun(runId);
            if (pre == null || (actorUserId != null && !actorUserId.equals(pre.userId()))) {
                throw new RunNotFoundException(runId);
            }
            tx.lockUserGuard(pre.userId());
            tx.lockThreadIndex(pre.threadId());
            RunRecord run = tx.lockRun(runId);
            if (run == null || (actorUserId != null && !actorUserId.equals(run.userId()))) {
                throw new RunNotFoundException(runId);
            }
            Instant now = tx.now();
            if (run.status() == RunStatus.PAUSED) {
                if (run.consumedByRunId() != null) {
                    throw new RunConflictException("run_conflict", "paused run 已被消费");
                }
                run.status().assertTransitionTo(RunStatus.RESUMED);
                String newRunId = RunIds.newRunId();
                tx.insertRun(new RunInsert(newRunId, run.userId(), run.module(),
                        run.graphModule(), run.threadId(), RunKind.RESUME, run.mode(),
                        run.profile(), runId, null, run.tenantId(), run.parentRunId(),
                        run.rootRunId(), run.agentId()));
                RunRecord updatedSource = RunRecord.builder(run)
                        .status(RunStatus.RESUMED)
                        .outcome("resumed")
                        .consumedByRunId(newRunId)
                        .endedAt(now)
                        .leaseOwner(null)
                        .leaseExpiresAt(null)
                        .build();
                tx.updateRun(updatedSource);
                RunDispatch.enqueue(tx, newRunId, 0L);
                return new ResumeResult(tx.findRun(runId), tx.findRun(newRunId), true);
            }
            if (run.status() == RunStatus.INTERRUPTED) {
                if (run.attempt() >= settings.run.maxAttempts) {
                    throw new RunConflictException("max_attempts",
                            "interrupted run 已达最大 attempt: " + run.attempt());
                }
                run.status().assertTransitionTo(RunStatus.QUEUED);
                RunRecord updated = RunRecord.builder(run)
                        .status(RunStatus.QUEUED)
                        .queuedAt(now)
                        .leaseOwner(null)
                        .leaseExpiresAt(null)
                        .errorCode(null)
                        .errorMessage(null)
                        .outcome(null)
                        .endedAt(null)
                        .build();
                tx.updateRun(updated);
                RunDispatch.enqueue(tx, runId, 0L);
                RunRecord fresh = tx.findRun(runId);
                return new ResumeResult(fresh, fresh, false);
            }
            throw new RunConflictException("run_conflict",
                    "当前状态不可 resume: " + run.status().wire());
        });
    }

    private static void audit(String action, String tenantId, String actorUserId,
                              String resourceId, String payload) {
        try {
            io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime.current()
                    .audit().record(tenantId == null ? "default" : tenantId,
                            actorUserId == null ? "system" : actorUserId,
                            action, "run", resourceId, payload);
        } catch (Exception ignored) {
            // 审计失败不阻断主流程
        }
    }

    // ── W3 维护/优雅让出 ─────────────────────────────────────────────

    /**
     * 优雅让出（W3 SIGTERM drain，v3 §6.3）：单事务 attempt-1、回 queued、
     * 清租约并经 {@link RunDispatch} 递增 dispatch_seq 入队；lease_epoch 不回退。
     */
    public RunRecord yieldRun(RunLease lease) {
        Objects.requireNonNull(lease, "lease");
        return store.inTransaction(tx -> {
            RunRecord run = tx.lockRun(lease.runId());
            if (run == null || run.status() != RunStatus.RUNNING
                    || !Objects.equals(run.leaseOwner(), lease.owner())
                    || run.leaseEpoch() != lease.epoch()) {
                throw new RunLeaseLostException(lease.runId(), lease.owner(), lease.epoch());
            }
            Instant now = tx.now();
            RunStatus.RUNNING.assertTransitionTo(RunStatus.QUEUED);
            RunRecord updated = RunRecord.builder(run)
                    .status(RunStatus.QUEUED)
                    .attempt(Math.max(run.attempt() - 1, 0))
                    .queuedAt(now)
                    .leaseOwner(null)
                    .leaseExpiresAt(null)
                    .outcome(null)
                    .errorCode(null)
                    .errorMessage(null)
                    .endedAt(null)
                    .build();
            tx.updateRun(updated);
            RunDispatch.enqueue(tx, lease.runId(), 0L);
            return tx.findRun(lease.runId());
        });
    }

    /**
     * 过期租约回收（W3 reaper）：条件迁移 running(过期) → interrupted；
     * attempt 未耗尽且 autoTakeover=true 时立即重排 queued + outbox，否则保留
     * interrupted 等人 /resume；attempt 耗尽 → failed/max_attempts。
     */
    public boolean reapExpiredLease(String runId, boolean autoTakeover) {
        return store.inTransaction(tx -> {
            RunRecord run = tx.lockRun(runId);
            if (run == null || run.status() != RunStatus.RUNNING) {
                return false;
            }
            Instant now = tx.now();
            if (run.leaseExpiresAt() != null && run.leaseExpiresAt().isAfter(now)) {
                return false;
            }
            RunStatus.RUNNING.assertTransitionTo(RunStatus.INTERRUPTED);
            RunRecord interrupted = RunRecord.builder(run)
                    .status(RunStatus.INTERRUPTED)
                    .leaseOwner(null)
                    .leaseExpiresAt(null)
                    .errorCode(RunErrorCode.LEASE_EXPIRED.wire())
                    .errorMessage("租约过期")
                    .build();
            tx.updateRun(interrupted);
            if (run.attempt() >= settings.run.maxAttempts) {
                RunStatus.INTERRUPTED.assertTransitionTo(RunStatus.FAILED);
                tx.updateRun(RunRecord.builder(interrupted)
                        .status(RunStatus.FAILED)
                        .outcome(RunErrorCode.MAX_ATTEMPTS.wire())
                        .errorCode(RunErrorCode.MAX_ATTEMPTS.wire())
                        .endedAt(now)
                        .build());
            } else if (autoTakeover) {
                RunStatus.INTERRUPTED.assertTransitionTo(RunStatus.QUEUED);
                tx.updateRun(RunRecord.builder(interrupted)
                        .status(RunStatus.QUEUED)
                        .outcome(null)
                        .errorCode(null)
                        .errorMessage(null)
                        .queuedAt(now)
                        .endedAt(null)
                        .build());
                RunDispatch.enqueue(tx, runId, 0L);
            }
            return true;
        });
    }

    /** 陈旧 interrupted 过期（超过 TTL 未处理）→ failed/interrupted_expired。 */
    public boolean expireInterrupted(String runId, int ttlSeconds) {
        return store.inTransaction(tx -> {
            RunRecord run = tx.lockRun(runId);
            if (run == null || run.status() != RunStatus.INTERRUPTED) {
                return false;
            }
            Instant now = tx.now();
            Instant cutoff = now.minusSeconds(Math.max(1, ttlSeconds));
            if (run.updatedAt() == null || run.updatedAt().isAfter(cutoff)) {
                return false;
            }
            RunStatus.INTERRUPTED.assertTransitionTo(RunStatus.FAILED);
            tx.updateRun(RunRecord.builder(run)
                    .status(RunStatus.FAILED)
                    .outcome(RunErrorCode.INTERRUPTED_EXPIRED.wire())
                    .errorCode(RunErrorCode.INTERRUPTED_EXPIRED.wire())
                    .endedAt(now)
                    .build());
            return true;
        });
    }

    /** 陈旧 queued 重发（W3）：queued_at 早于 staleSeconds 时新 dispatch_seq 入队。 */
    public boolean resendStaleQueued(String runId, int staleSeconds) {
        return store.inTransaction(tx -> {
            RunRecord run = tx.lockRun(runId);
            if (run == null || run.status() != RunStatus.QUEUED) {
                return false;
            }
            Instant now = tx.now();
            Instant at = run.queuedAt() != null ? run.queuedAt() : run.createdAt();
            if (at == null || !at.isBefore(now.minusSeconds(Math.max(1, staleSeconds)))) {
                return false;
            }
            RunDispatch.enqueue(tx, runId, 0L);
            return true;
        });
    }

    // ── steer ───────────────────────────────────────────────────────

    /** steer（默认 kind=user）：仅 running 接受，未消费队列上限 16。 */
    public RunSteer steer(String runId, String userId, String content) {
        return steer(runId, userId, RunSteer.KIND_USER, content);
    }

    /**
     * 持久化 steer（v2 §5.4 / P2-4）：先锁 run 行校验属主与 running，再统计
     * 未消费数（&gt;=16 抛 rate_limited），最后 INSERT；与 W2 节点边界消费
     * 的「追加 state + 置 consumed + 写事件」同事务模型配套。
     */
    public RunSteer steer(String runId, String userId, String kind, String content) {
        if (userId == null || userId.isEmpty()) {
            throw new IllegalArgumentException("userId 不能为空");
        }
        if (content == null) {
            throw new IllegalArgumentException("steer content 不能为空");
        }
        String normalizedKind = kind == null || kind.isEmpty() ? RunSteer.KIND_USER : kind;
        if (!RunSteer.KIND_USER.equals(normalizedKind)
                && !RunSteer.KIND_SYSTEM.equals(normalizedKind)) {
            throw new IllegalArgumentException("steer kind 必须是 user|system: " + kind);
        }
        return store.inTransaction(tx -> {
            RunRecord run = tx.lockRun(runId);
            if (run == null || !run.userId().equals(userId)) {
                throw new RunNotFoundException(runId);
            }
            if (run.status() != RunStatus.RUNNING) {
                throw new RunConflictException("run_conflict",
                        "仅 running run 可 steer: " + run.status().wire());
            }
            long pending = tx.countPendingSteers(runId);
            if (pending >= MAX_PENDING_STEERS) {
                throw new RunQuotaExceededException("rate_limited",
                        "steer 队列已满（上限 " + MAX_PENDING_STEERS + "）",
                        pending, MAX_PENDING_STEERS);
            }
            long id = tx.insertSteer(runId, userId, normalizedKind, content);
            return new RunSteer(id, runId, userId, normalizedKind, content, null, tx.now());
        });
    }
}
