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
    public Optional<RunRecord> findRunByResumeOf(String resumeOf) {
        if (resumeOf == null) {
            return Optional.empty();
        }
        return read(() -> state.runs.values().stream()
                .filter(r -> resumeOf.equals(r.resumeOf()))
                .findFirst());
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
