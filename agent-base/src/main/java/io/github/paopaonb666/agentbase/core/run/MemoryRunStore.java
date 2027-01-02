package io.github.paopaonb666.agentbase.core.run;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 内存版 RunStore（开发/单测用；无崩溃恢复承诺，v2 §3.4）。
 *
 * <p>用全局 {@link ReentrantLock} + 状态快照实现事务原子性：事务失败丢弃
 * 工作副本、成功整体替换；读写串行化，语义（状态机/CAS/配额/租约 fencing/
 * 序号分配）与 {@link MysqlRunStore} 对齐，但并发不是真实多连接并发。
 */
public final class MemoryRunStore implements RunStore {

    private final ReentrantLock lock = new ReentrantLock();
    private final java.util.Map<String, java.util.Map<String, Object>> workers =
            new java.util.concurrent.ConcurrentHashMap<>();

    @Override
    public void heartbeatWorker(String instanceId, String role) {
        java.util.Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("instance_id", instanceId);
        row.put("role", role == null ? "worker" : role);
        row.put("last_heartbeat_at", java.time.Instant.now().toString());
        row.put("status", "running");
        workers.put(instanceId, row);
    }

    @Override
    public void markWorkerStopped(String instanceId) {
        java.util.Map<String, Object> row = workers.get(instanceId);
        if (row != null) {
            row.put("status", "stopped");
            row.put("last_heartbeat_at", java.time.Instant.now().toString());
        }
    }

    @Override
    public int markStaleWorkersStopped(int staleSeconds) {
        java.time.Instant cutoff = java.time.Instant.now().minusSeconds(Math.max(0, staleSeconds));
        int changed = 0;
        for (java.util.Map<String, Object> row : workers.values()) {
            if (!"running".equals(row.get("status"))) {
                continue;
            }
            Object hb = row.get("last_heartbeat_at");
            if (hb == null) {
                continue;
            }
            try {
                if (java.time.Instant.parse(String.valueOf(hb)).isBefore(cutoff)) {
                    row.put("status", "stopped");
                    changed++;
                }
            } catch (Exception ignored) {
            }
        }
        return changed;
    }

    @Override
    public List<java.util.Map<String, Object>> listWorkers() {
        List<java.util.Map<String, Object>> out = new java.util.ArrayList<>();
        for (java.util.Map<String, Object> row : workers.values()) {
            out.add(new java.util.LinkedHashMap<>(row));
        }
        out.sort(java.util.Comparator.comparing(m -> String.valueOf(m.get("instance_id"))));
        return out;
    }
    private State state = new State();

    @Override
    public <T> T inTransaction(Function<RunTx, T> work) {
        lock.lock();
        try {
            State working = state.copy();
            MemoryTx tx = new MemoryTx(working);
            T result = work.apply(tx);
            state = working;
            return result;
        } finally {
            lock.unlock();
        }
    }

    private <T> T read(Supplier<T> supplier) {
        lock.lock();
        try {
            return supplier.get();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<RunRecord> findRun(String runId) {
        return read(() -> Optional.ofNullable(state.runs.get(runId)));
    }

    @Override
    public List<RunRecord> listRunsByThread(String threadId) {
        return read(() -> state.runs.values().stream()
                .filter(r -> r.threadId().equals(threadId))
                .sorted(Comparator.comparing(RunRecord::createdAt).thenComparing(RunRecord::runId))
                .toList());
    }

    @Override
    public List<RunRecord> listOccupyingRunsByThread(String threadId) {
        return read(() -> state.runs.values().stream()
                .filter(r -> r.threadId().equals(threadId) && r.status().isOccupying())
                .sorted(Comparator.comparing(RunRecord::createdAt).thenComparing(RunRecord::runId))
                .toList());
    }

    @Override
    public long countOccupyingRunsByUser(String userId) {
        return read(() -> state.runs.values().stream()
                .filter(r -> r.userId().equals(userId) && r.status().isOccupying())
                .count());
    }

    @Override
    public List<RunRecord> listRunsByParent(String parentRunId) {
        return read(() -> state.runs.values().stream()
                .filter(r -> parentRunId != null && parentRunId.equals(r.parentRunId()))
                .sorted(Comparator.comparing(RunRecord::createdAt).thenComparing(RunRecord::runId))
                .toList());
    }

    @Override
    public Optional<RunRecord> findRunByResumeOf(String resumeOf) {
        if (resumeOf == null) {
            return Optional.empty();
        }
        return read(() -> state.runs.values().stream()
                .filter(r -> resumeOf.equals(r.resumeOf()))
                .findFirst());
    }

    @Override
    public void insertUsageRecords(List<UsageRecordDraft> records) {
        if (records == null || records.isEmpty()) {
            return;
        }
        inTransaction(tx -> {
            tx.insertUsageRecords(records);
            return null;
        });
    }

    @Override
    public Optional<RunInput> findRunInput(String runId) {
        return read(() -> Optional.ofNullable(state.inputs.get(runId)));
    }

    @Override
    public List<RunEventRecord> listEvents(String runId, long afterSeq, int limit) {
        return read(() -> {
            List<RunEventRecord> events = state.events.getOrDefault(runId, List.of());
            List<RunEventRecord> out = new ArrayList<>();
            for (RunEventRecord event : events) {
                if (event.seq() > afterSeq) {
                    out.add(event);
                    if (limit > 0 && out.size() >= limit) {
                        break;
                    }
                }
            }
            return out;
        });
    }

    @Override
    public List<RunSteer> listPendingSteers(String runId, int limit) {
        return read(() -> pendingSteers(state, runId, limit));
    }

    @Override
    public List<RunOutboxEvent> listOutboxEvents() {
        return read(() -> state.outbox.values().stream()
                .sorted(Comparator.comparing(RunOutboxEvent::createdAt)
                        .thenComparing(RunOutboxEvent::eventId))
                .toList());
    }

    @Override
    public boolean isThreadDeleted(String threadId) {
        return read(() -> state.threadDeletions.contains(threadId));
    }

    @Override
    public boolean heartbeat(RunLease lease, int leaseSeconds) {
        lock.lock();
        try {
            RunRecord run = state.runs.get(lease.runId());
            if (run == null || run.status() != RunStatus.RUNNING
                    || !java.util.Objects.equals(run.leaseOwner(), lease.owner())
                    || run.leaseEpoch() != lease.epoch()) {
                return false;
            }
            Instant now = Instant.now();
            state.runs.put(lease.runId(), RunRecord.builder(run)
                    .leaseExpiresAt(now.plusSeconds(Math.max(1, leaseSeconds)))
                    .heartbeatAt(now)
                    .updatedAt(now)
                    .build());
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean isLeaseHeld(RunLease lease) {
        return read(() -> {
            RunRecord run = state.runs.get(lease.runId());
            return run != null && run.status() == RunStatus.RUNNING
                    && java.util.Objects.equals(run.leaseOwner(), lease.owner())
                    && run.leaseEpoch() == lease.epoch()
                    && run.leaseExpiresAt() != null
                    && run.leaseExpiresAt().isAfter(Instant.now());
        });
    }

    @Override
    public List<UsageRecord> listUsageByRun(String runId) {
        return read(() -> state.usage.stream()
                .filter(u -> runId != null && runId.equals(u.runId()))
                .sorted(Comparator.comparingLong(UsageRecord::id))
                .toList());
    }

    @Override
    public List<UsageRecord> listUsageByUser(String userId, int limit) {
        int max = limit <= 0 ? Integer.MAX_VALUE : limit;
        return read(() -> state.usage.stream()
                .filter(u -> userId != null && userId.equals(u.userId()))
                .sorted(Comparator.comparing(UsageRecord::createdAt)
                        .thenComparingLong(UsageRecord::id))
                .limit(max)
                .toList());
    }

    @Override
    public List<RunOutboxEvent> claimOutboxBatch(String instance, int limit) {
        lock.lock();
        try {
            Instant now = Instant.now();
            List<RunOutboxEvent> candidates = state.outbox.values().stream()
                    .filter(e -> "pending".equals(e.status()) && e.availableAt() != null
                            && !e.availableAt().isAfter(now))
                    .sorted(Comparator.comparing(RunOutboxEvent::createdAt)
                            .thenComparing(RunOutboxEvent::eventId))
                    .limit(Math.max(1, limit))
                    .toList();
            List<RunOutboxEvent> claimed = new ArrayList<>(candidates.size());
            for (RunOutboxEvent e : candidates) {
                RunOutboxEvent updated = new RunOutboxEvent(e.eventId(), e.eventType(),
                        e.payloadJson(), "inflight", e.attempts(), e.createdAt(), e.availableAt(),
                        e.publishedAt(), instance, now);
                state.outbox.put(e.eventId(), updated);
                claimed.add(updated);
            }
            return claimed;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int resetStaleOutboxInflight(int staleSeconds) {
        lock.lock();
        try {
            Instant cutoff = Instant.now().minusSeconds(Math.max(1, staleSeconds));
            int reset = 0;
            for (RunOutboxEvent e : new ArrayList<>(state.outbox.values())) {
                if ("inflight".equals(e.status()) && e.claimedAt() != null
                        && e.claimedAt().isBefore(cutoff)) {
                    state.outbox.put(e.eventId(), new RunOutboxEvent(e.eventId(), e.eventType(),
                            e.payloadJson(), "pending", e.attempts(), e.createdAt(),
                            e.availableAt(), e.publishedAt(), null, null));
                    reset++;
                }
            }
            return reset;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean markOutboxPublished(String eventId, String instance) {
        lock.lock();
        try {
            RunOutboxEvent e = state.outbox.get(eventId);
            if (e == null || !"inflight".equals(e.status())
                    || !java.util.Objects.equals(e.claimedBy(), instance)) {
                return false;
            }
            state.outbox.put(eventId, new RunOutboxEvent(e.eventId(), e.eventType(),
                    e.payloadJson(), "published", e.attempts(), e.createdAt(), e.availableAt(),
                    Instant.now(), e.claimedBy(), e.claimedAt()));
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int markOutboxFailure(String eventId, String instance) {
        lock.lock();
        try {
            RunOutboxEvent e = state.outbox.get(eventId);
            if (e == null || !"inflight".equals(e.status())
                    || !java.util.Objects.equals(e.claimedBy(), instance)) {
                return 0;
            }
            int attempts = e.attempts() + 1;
            boolean dead = attempts >= 20;
            long delay = dead ? 0 : Math.min(60L, 1L << Math.min(attempts, 6));
            Instant now = Instant.now();
            state.outbox.put(eventId, new RunOutboxEvent(e.eventId(), e.eventType(),
                    e.payloadJson(), dead ? "dead" : "pending", attempts, e.createdAt(),
                    dead ? e.availableAt() : now.plusSeconds(delay), e.publishedAt(), null, null));
            return 1;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public OutboxStats outboxStats() {
        return read(() -> {
            Instant now = Instant.now();
            long pending = 0;
            long dead = 0;
            long inflight = 0;
            Instant oldest = null;
            for (RunOutboxEvent e : state.outbox.values()) {
                switch (e.status()) {
                    case "pending" -> {
                        pending++;
                        if (oldest == null || e.createdAt().isBefore(oldest)) {
                            oldest = e.createdAt();
                        }
                    }
                    case "dead" -> dead++;
                    case "inflight" -> inflight++;
                    default -> { }
                }
            }
            long age = oldest == null ? 0 : Math.max(0, now.getEpochSecond() - oldest.getEpochSecond());
            return new OutboxStats(pending, dead, inflight, age);
        });
    }

    @Override
    public List<String> findExpiredLeaseRunIds(int limit) {
        return read(() -> {
            Instant now = Instant.now();
            return state.runs.values().stream()
                    .filter(r -> r.status() == RunStatus.RUNNING && r.leaseExpiresAt() != null
                            && !r.leaseExpiresAt().isAfter(now))
                    .sorted(Comparator.comparing(RunRecord::leaseExpiresAt))
                    .limit(Math.max(1, limit))
                    .map(RunRecord::runId)
                    .toList();
        });
    }

    @Override
    public List<String> findStaleQueuedRunIds(int staleSeconds, int limit) {
        return read(() -> {
            Instant cutoff = Instant.now().minusSeconds(Math.max(1, staleSeconds));
            return state.runs.values().stream()
                    .filter(r -> r.status() == RunStatus.QUEUED)
                    .filter(r -> {
                        Instant at = r.queuedAt() != null ? r.queuedAt() : r.createdAt();
                        return at != null && at.isBefore(cutoff);
                    })
                    .sorted(Comparator.comparing(RunRecord::createdAt))
                    .limit(Math.max(1, limit))
                    .map(RunRecord::runId)
                    .toList();
        });
    }

    @Override
    public List<String> findStaleInterruptedRunIds(int ttlSeconds, int limit) {
        return read(() -> {
            Instant cutoff = Instant.now().minusSeconds(Math.max(1, ttlSeconds));
            return state.runs.values().stream()
                    .filter(r -> r.status() == RunStatus.INTERRUPTED)
                    .filter(r -> r.updatedAt() != null && r.updatedAt().isBefore(cutoff))
                    .sorted(Comparator.comparing(RunRecord::updatedAt))
                    .limit(Math.max(1, limit))
                    .map(RunRecord::runId)
                    .toList();
        });
    }

    @Override
    public RetentionResult purgeExpiredRuns(int runRetentionDays, int eventsRetentionDays,
                                            int batchSize) {
        lock.lock();
        try {
            Instant now = Instant.now();
            Instant runCutoff = now.minusSeconds(runRetentionDays * 86400L);
            List<RunRecord> expired = state.runs.values().stream()
                    .filter(r -> r.status().isTerminal() && r.endedAt() != null
                            && r.endedAt().isBefore(runCutoff))
                    .sorted(Comparator.comparing(RunRecord::endedAt))
                    .limit(Math.max(1, batchSize))
                    .toList();
            int runs = 0;
            int events = 0;
            int steers = 0;
            for (RunRecord run : expired) {
                List<RunEventRecord> evs = state.events.remove(run.runId());
                events += evs == null ? 0 : evs.size();
                List<RunSteer> sts = state.steers.remove(run.runId());
                steers += sts == null ? 0 : sts.size();
                state.runs.remove(run.runId());
                state.inputs.remove(run.runId());
                runs++;
            }
            Instant eventsCutoff = now.minusSeconds(eventsRetentionDays * 86400L);
            for (Map.Entry<String, List<RunEventRecord>> e : new ArrayList<>(state.events.entrySet())) {
                if (!state.runs.containsKey(e.getKey())) {
                    List<RunEventRecord> kept = new ArrayList<>();
                    for (RunEventRecord ev : e.getValue()) {
                        if (ev.createdAt() != null && ev.createdAt().isBefore(eventsCutoff)) {
                            events++;
                        } else {
                            kept.add(ev);
                        }
                    }
                    if (kept.isEmpty()) {
                        state.events.remove(e.getKey());
                    } else {
                        state.events.put(e.getKey(), kept);
                    }
                }
            }
            Instant steerCutoff = now.minusSeconds(7 * 86400L);
            for (Map.Entry<String, List<RunSteer>> e : new ArrayList<>(state.steers.entrySet())) {
                List<RunSteer> kept = new ArrayList<>();
                for (RunSteer s : e.getValue()) {
                    if (s.consumedAt() != null && s.consumedAt().isBefore(steerCutoff)) {
                        steers++;
                    } else {
                        kept.add(s);
                    }
                }
                if (kept.isEmpty()) {
                    state.steers.remove(e.getKey());
                } else {
                    state.steers.put(e.getKey(), kept);
                }
            }
            return new RetentionResult(runs, events, steers);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<String> findUnfinalizedRunIds(int limit) {
        return read(() -> {
            Instant cutoff = Instant.now().minusSeconds(60);
            return state.runs.values().stream()
                    .filter(r -> r.endedAt() != null && r.finalizedAt() == null
                            && r.endedAt().isBefore(cutoff))
                    .sorted(Comparator.comparing(RunRecord::endedAt))
                    .limit(Math.max(1, limit))
                    .map(RunRecord::runId)
                    .toList();
        });
    }

    @Override
    public EngineStats engineStats() {
        return read(() -> {
            Map<RunStatus, Long> active = new LinkedHashMap<>();
            for (RunStatus status : RunStatus.OCCUPYING) {
                long n = state.runs.values().stream().filter(r -> r.status() == status).count();
                if (n > 0) {
                    active.put(status, n);
                }
            }
            Instant now = Instant.now();
            long oldestQueued = 0;
            for (RunRecord r : state.runs.values()) {
                if (r.status() == RunStatus.QUEUED && r.queuedAt() != null) {
                    oldestQueued = Math.max(oldestQueued,
                            Math.max(0, now.getEpochSecond() - r.queuedAt().getEpochSecond()));
                }
            }
            long inflight = state.runs.values().stream()
                    .filter(r -> r.status() == RunStatus.RUNNING).count();
            return new EngineStats(active, oldestQueued, inflight);
        });
    }

    @Override
    public List<RunRecord> listRunsByUser(String userId, String threadId, String status,
                                          String beforeRunId, int limit) {
        return read(() -> {
            int max = Math.max(1, Math.min(limit <= 0 ? 20 : limit, 100));
            Comparator<RunRecord> order = Comparator
                    .comparing((RunRecord r) -> r.createdAt() == null ? Instant.EPOCH : r.createdAt())
                    .thenComparing(RunRecord::runId)
                    .reversed();
            RunRecord before = beforeRunId == null ? null : state.runs.get(beforeRunId);
            if (beforeRunId != null && (before == null || !before.userId().equals(userId))) {
                return List.of();
            }
            return state.runs.values().stream()
                    .filter(r -> userId != null && userId.equals(r.userId()))
                    .filter(r -> threadId == null || threadId.isEmpty() || threadId.equals(r.threadId()))
                    .filter(r -> status == null || status.isEmpty() || r.status().wire().equals(status))
                    .filter(r -> before == null || order.compare(r, before) > 0)
                    .sorted(order)
                    .limit(max)
                    .toList();
        });
    }

    @Override
    public void close() {
        // 内存状态随实例回收，无资源可释放。
    }

    private static List<RunSteer> pendingSteers(State state, String runId, int limit) {
        int max = limit <= 0 ? Integer.MAX_VALUE : limit;
        List<RunSteer> out = new ArrayList<>();
        for (RunSteer steer : state.steers.getOrDefault(runId, List.of())) {
            if (!steer.consumed()) {
                out.add(steer);
                if (out.size() >= max) {
                    break;
                }
            }
        }
        return List.copyOf(out);
    }

    /** 内存状态快照（事务工作副本/回滚用）。 */
    private static final class State {
        final Map<String, RunRecord> runs = new LinkedHashMap<>();
        final Map<String, List<RunEventRecord>> events = new HashMap<>();
        final Map<String, List<RunSteer>> steers = new HashMap<>();
        final Map<String, RunInput> inputs = new HashMap<>();
        final Map<String, RunOutboxEvent> outbox = new LinkedHashMap<>();
        final Set<String> threadDeletions = new HashSet<>();
        final Set<String> userGuards = new HashSet<>();
        final List<UsageRecord> usage = new ArrayList<>();
        long steerIdSeq = 0;
        long usageIdSeq = 0;

        State copy() {
            State copy = new State();
            copy.runs.putAll(runs);
            events.forEach((k, v) -> copy.events.put(k, new ArrayList<>(v)));
            steers.forEach((k, v) -> copy.steers.put(k, new ArrayList<>(v)));
            copy.inputs.putAll(inputs);
            copy.outbox.putAll(outbox);
            copy.threadDeletions.addAll(threadDeletions);
            copy.userGuards.addAll(userGuards);
            copy.usage.addAll(usage);
            copy.steerIdSeq = steerIdSeq;
            copy.usageIdSeq = usageIdSeq;
            return copy;
        }
    }

    private static final class MemoryTx implements RunTx {
        private final State state;

        MemoryTx(State state) {
            this.state = state;
        }

        @Override
        public java.sql.Connection connection() {
            return null;
        }

        @Override
        public Instant now() {
            return Instant.now();
        }

        @Override
        public RunRecord findRun(String runId) {
            return state.runs.get(runId);
        }

        @Override
        public RunRecord lockRun(String runId) {
            return state.runs.get(runId);
        }

        @Override
        public void lockThreadIndex(String threadId) {
            // 全局锁已串行化；不创建占位索引行。
        }

        @Override
        public void lockUserGuard(String userId) {
            state.userGuards.add(userId);
        }

        @Override
        public List<RunRecord> listOccupyingRunsByThread(String threadId) {
            return state.runs.values().stream()
                    .filter(r -> r.threadId().equals(threadId) && r.status().isOccupying())
                    .sorted(Comparator.comparing(RunRecord::createdAt).thenComparing(RunRecord::runId))
                    .toList();
        }

        @Override
        public List<RunRecord> listOccupyingRunsByUser(String userId) {
            return state.runs.values().stream()
                    .filter(r -> r.userId().equals(userId) && r.status().isOccupying())
                    .sorted(Comparator.comparing(RunRecord::createdAt).thenComparing(RunRecord::runId))
                    .toList();
        }

        @Override
        public void insertRun(RunInsert run) {
            if (state.runs.containsKey(run.runId())) {
                throw new RunConflictException("run_exists", "run 已存在: " + run.runId());
            }
            if (run.resumeOf() != null && state.runs.values().stream()
                    .anyMatch(r -> run.resumeOf().equals(r.resumeOf()))) {
                throw new RunConflictException("resume_conflict",
                        "同一源 run 只能被 resume 一次: " + run.resumeOf());
            }
            Instant now = now();
            state.runs.put(run.runId(), RunRecord.builder()
                    .runId(run.runId())
                    .userId(run.userId())
                    .module(run.module())
                    .graphModule(run.graphModule())
                    .threadId(run.threadId())
                    .kind(run.kind())
                    .mode(run.mode())
                    .profile(run.profile())
                    .status(RunStatus.QUEUED)
                    .attempt(0)
                    .leaseEpoch(0)
                    .promptTokens(0)
                    .completionTokens(0)
                    .llmCalls(0)
                    .lastSeq(0)
                    .createdAt(now)
                    .updatedAt(now)
                    .dispatchSeq(0)
                    .busyRetries(0)
                    .queuedAt(now)
                    .eventsPrunedBeforeSeq(0)
                    .resumeOf(run.resumeOf())
                    .turnNodeId(run.turnNodeId())
                    .tenantId(run.tenantId())
                    .parentRunId(run.parentRunId())
                    .rootRunId(run.rootRunId())
                    .agentId(run.agentId())
                    .build());
        }

        @Override
        public void updateRun(RunRecord run) {
            RunRecord existing = state.runs.get(run.runId());
            if (existing == null) {
                throw new RunNotFoundException(run.runId());
            }
            state.runs.put(run.runId(), RunRecord.builder(run)
                    .createdAt(existing.createdAt())
                    .updatedAt(now())
                    .build());
        }

        @Override
        public String enqueueDispatch(String runId, long delaySeconds) {
            RunRecord run = state.runs.get(runId);
            if (run == null) {
                throw new RunNotFoundException(runId);
            }
            long delay = Math.max(0L, delaySeconds);
            int nextSeq = run.dispatchSeq() + 1;
            Instant now = now();
            state.runs.put(runId, RunRecord.builder(run)
                    .dispatchSeq(nextSeq)
                    .updatedAt(now)
                    .build());
            String eventId = RunDispatch.eventId(runId, nextSeq);
            Instant availableAt = delay == 0 ? now : now.plusSeconds(delay);
            state.outbox.putIfAbsent(eventId, new RunOutboxEvent(
                    eventId, RunDispatch.EVENT_TYPE, RunDispatch.payload(runId), "pending", 0,
                    now, availableAt, null, null, null));
            return eventId;
        }

        @Override
        public List<Long> appendEvents(String runId, String leaseOwner, long leaseEpoch,
                                       int attempt, List<RunEventDraft> events) {
            if (events == null || events.isEmpty()) {
                return List.of();
            }
            RunRecord run = state.runs.get(runId);
            if (run == null || run.status() != RunStatus.RUNNING
                    || !java.util.Objects.equals(run.leaseOwner(), leaseOwner)
                    || run.leaseEpoch() != leaseEpoch) {
                throw new RunLeaseLostException(runId, leaseOwner, leaseEpoch);
            }
            Instant now = now();
            List<RunEventRecord> list = state.events.computeIfAbsent(runId, k -> new ArrayList<>());
            List<Long> seqs = new ArrayList<>(events.size());
            long seq = run.lastSeq();
            int rowAttempt = attempt > 0 ? attempt : run.attempt();
            for (RunEventDraft draft : events) {
                seq++;
                seqs.add(seq);
                list.add(new RunEventRecord(runId, seq, rowAttempt, draft.eventType(),
                        draft.eventJson(), now));
            }
            state.runs.put(runId, RunRecord.builder(run)
                    .lastSeq(seq)
                    .updatedAt(now)
                    .build());
            return List.copyOf(seqs);
        }

        @Override
        public void insertRunInput(RunInput input) {
            if (!state.runs.containsKey(input.runId())) {
                throw new RunNotFoundException(input.runId());
            }
            state.inputs.put(input.runId(), input);
        }

        @Override
        public int pruneRunEvents(String runId, int keep) {
            List<RunEventRecord> list = state.events.get(runId);
            if (list == null || list.size() <= Math.max(1, keep)) {
                return 0;
            }
            int cut = list.size() - Math.max(1, keep);
            long cutoff = list.get(cut - 1).seq();
            List<RunEventRecord> kept = new ArrayList<>();
            for (RunEventRecord event : list) {
                if (event.seq() > cutoff) {
                    kept.add(event);
                }
            }
            state.events.put(runId, kept);
            return (int) cutoff;
        }

        @Override
        public long insertSteer(String runId, String userId, String kind, String content) {
            long id = ++state.steerIdSeq;
            state.steers.computeIfAbsent(runId, k -> new ArrayList<>())
                    .add(new RunSteer(id, runId, userId, kind, content, null, now()));
            return id;
        }

        @Override
        public long countPendingSteers(String runId) {
            return state.steers.getOrDefault(runId, List.of()).stream()
                    .filter(s -> !s.consumed())
                    .count();
        }

        @Override
        public List<RunSteer> lockPendingSteers(String runId, int limit) {
            return pendingSteers(state, runId, limit);
        }

        @Override
        public int markSteersConsumed(List<Long> ids) {
            if (ids == null || ids.isEmpty()) {
                return 0;
            }
            Set<Long> wanted = new HashSet<>(ids);
            int changed = 0;
            Instant now = now();
            for (Map.Entry<String, List<RunSteer>> entry : state.steers.entrySet()) {
                List<RunSteer> list = entry.getValue();
                for (int i = 0; i < list.size(); i++) {
                    RunSteer steer = list.get(i);
                    if (!steer.consumed() && wanted.contains(steer.id())) {
                        list.set(i, new RunSteer(steer.id(), steer.runId(), steer.userId(),
                                steer.kind(), steer.content(), now, steer.createdAt()));
                        changed++;
                    }
                }
            }
            return changed;
        }

        @Override
        public void insertThreadDeletion(String threadId) {
            state.threadDeletions.add(threadId);
        }

        @Override
        public boolean isThreadDeleted(String threadId) {
            return state.threadDeletions.contains(threadId);
        }

        @Override
        public void insertUsageRecords(List<UsageRecordDraft> records) {
            if (records == null || records.isEmpty()) {
                return;
            }
            Instant now = now();
            for (UsageRecordDraft r : records) {
                long id = ++state.usageIdSeq;
                state.usage.add(new UsageRecord(id, r.runId(), r.userId(), r.module(), r.threadId(),
                        r.source(), r.profile(), r.model(), r.promptTokens(), r.completionTokens(),
                        r.totalTokens(), r.durationMs(), r.ok(), r.fallbackIndex(), r.errorKind(),
                        r.attempt(), now));
            }
        }
    }
}
