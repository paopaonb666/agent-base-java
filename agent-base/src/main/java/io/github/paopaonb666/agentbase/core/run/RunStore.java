package io.github.paopaonb666.agentbase.core.run;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Run 存储 SPI（W1 冻结接口）：MySQL（{@link MysqlRunStore}）与内存
 * （{@link MemoryRunStore}）两套实现；所有写路径经
 * {@link #inTransaction(Function)} 获得原子事务与整事务重试（MySQL 1213/1205）。
 */
public interface RunStore extends AutoCloseable {

    /**
     * 在事务内执行 work：MySQL 单连接事务 + 1213/1205 整事务重试（最多 3 次）；
     * 内存实现全局锁 + 状态快照回滚。work 抛出的运行时异常回滚后原样抛出。
     */
    <T> T inTransaction(Function<RunTx, T> work);

    Optional<RunRecord> findRun(String runId);

    List<RunRecord> listRunsByThread(String threadId);

    List<RunRecord> listOccupyingRunsByThread(String threadId);

    long countOccupyingRunsByUser(String userId);

    Optional<RunRecord> findRunByResumeOf(String resumeOf);

    /** W10：列出某父 run 的子 run（按创建时间升序）。 */
    default List<RunRecord> listRunsByParent(String parentRunId) {
        return List.of();
    }

    /** W13：worker 实例心跳（HA 多副本可观测）。 */
    default void heartbeatWorker(String instanceId, String role) {}

    /** W13：worker 停机标记。 */
    default void markWorkerStopped(String instanceId) {}

    /** W13：列出已注册 worker 实例（instance_id/role/last_heartbeat_at/status）。 */
    default List<Map<String, Object>> listWorkers() {
        return List.of();
    }

    /** W19：把心跳超时仍标记 running 的 worker 置为 stopped，返回处理行数。 */
    default int markStaleWorkersStopped(int staleSeconds) {
        return 0;
    }

    /** 按 seq 升序读取 seq > afterSeq 的事件，最多 limit 条（W4 回放用）。 */
    List<RunEventRecord> listEvents(String runId, long afterSeq, int limit);

    /** 未消费 steer（按 id 升序）。 */
    List<RunSteer> listPendingSteers(String runId, int limit);

    /** 全部 outbox 行（按 created_at, event_id 升序；W1 测试/W3 观测用）。 */
    List<RunOutboxEvent> listOutboxEvents();

    boolean isThreadDeleted(String threadId);

    /**
     * 心跳续约（W2 §6.1）：仅当 run 仍为 running 且 lease owner/epoch 匹配时
     * 更新 lease_expires_at/heartbeat_at。返回 true=续约成功，false=影响 0 行
     * （确定易主/已终止，调用方必须立即自弃）。
     */
    default boolean heartbeat(RunLease lease, int leaseSeconds) {
        throw new UnsupportedOperationException("heartbeat not supported");
    }

    /**
     * 工具调用前租约栅栏（W2 §6.2）：DB 校验 run 仍由该 lease 持有且未过期。
     */
    default boolean isLeaseHeld(RunLease lease) {
        return false;
    }

    /** 查询某 run 的 usage_records（按 id 升序；W2/W4 用）。 */
    default List<UsageRecord> listUsageByRun(String runId) {
        return List.of();
    }

    /** 查询某用户 usage_records（W4/W5 用；默认空）。 */
    default List<UsageRecord> listUsageByUser(String userId, int limit) {
        return List.of();
    }

    // ── W3：outbox relay / maintenance ───────────────────────────────

    record OutboxStats(long pending, long dead, long inflight, long oldestPendingSeconds) {
    }

    record RetentionResult(int runs, int events, int steers) {
    }

    record EngineStats(Map<RunStatus, Long> activeByStatus, long oldestQueuedAgeSeconds,
                       long inflightRuns) {
    }

    /** 两阶段 relay TX1：领取 available_at 到期的 pending 批次并标记 inflight。 */
    default List<RunOutboxEvent> claimOutboxBatch(String instance, int limit) {
        return List.of();
    }

    /** 残留自愈：把 claimed_at 早于 staleSeconds 的 inflight 行重置为 pending。 */
    default int resetStaleOutboxInflight(int staleSeconds) {
        return 0;
    }

    /** TX2 成功结算：仅当仍为 inflight 且 claimed_by 匹配时置 published。 */
    default boolean markOutboxPublished(String eventId, String instance) {
        return false;
    }

    /** TX2 失败结算：attempts+1，退避回 pending，达到 20 次置 dead。 */
    default int markOutboxFailure(String eventId, String instance) {
        return 0;
    }

    default OutboxStats outboxStats() {
        return new OutboxStats(0, 0, 0, 0);
    }

    /** 过期租约候选（status=running AND lease_expires_at <= NOW(6)）。 */
    default List<String> findExpiredLeaseRunIds(int limit) {
        return List.of();
    }

    /** 陈旧 queued 候选（COALESCE(queued_at, created_at) 早于 staleSeconds）。 */
    default List<String> findStaleQueuedRunIds(int staleSeconds, int limit) {
        return List.of();
    }

    /** 陈旧 interrupted 候选（updated_at 早于 ttlSeconds）。 */
    default List<String> findStaleInterruptedRunIds(int ttlSeconds, int limit) {
        return List.of();
    }

    /** 保留期清理一批：终态 run + 其 events/steers，以及孤立过期 events/已消费 steers。 */
    default RetentionResult purgeExpiredRuns(int runRetentionDays, int eventsRetentionDays,
                                             int batchSize) {
        return new RetentionResult(0, 0, 0);
    }

    /** 待 Finalizer 补跑候选（ended_at 非空、finalized_at 为空且已过 1 分钟）。 */
    default List<String> findUnfinalizedRunIds(int limit) {
        return List.of();
    }

    /** 批量写入非 run 来源计量（W5 UsageRecorder 批刷；默认不支持）。 */
    default void insertUsageRecords(List<UsageRecordDraft> records) {
        if (records != null && !records.isEmpty()) {
            throw new UnsupportedOperationException("insertUsageRecords not supported");
        }
    }

    /** 读取 run 输入快照（W4；不存在返回 empty）。 */
    default Optional<RunInput> findRunInput(String runId) {
        return Optional.empty();
    }

    /** 当前用户 run 列表（W4）：可按 thread/status 过滤，created_at,run_id 降序键集分页。 */
    default List<RunRecord> listRunsByUser(String userId, String threadId, String status,
                                           String beforeRunId, int limit) {
        return List.of();
    }

    /** 运行态观测：各 occupying 状态计数、最老 queued 等待秒数、running 数。 */
    default EngineStats engineStats() {
        return new EngineStats(Map.of(), 0, 0);
    }

    @Override
    void close();
}
