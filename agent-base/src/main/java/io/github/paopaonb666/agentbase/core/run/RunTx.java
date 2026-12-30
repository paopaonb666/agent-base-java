package io.github.paopaonb666.agentbase.core.run;

import java.sql.Connection;
import java.time.Instant;
import java.util.List;

/**
 * Run 存储的事务内视图（W1 冻结接口）：所有方法在同一连接/同一事务内执行。
 * MySQL 实现用 {@code SELECT ... FOR UPDATE} 串行化行锁，内存实现用全局锁 +
 * 快照回滚。{@link RunService} 的全部 CAS / 配额事务都通过本接口完成。
 */
public interface RunTx {

    /**
     * 当前事务的 JDBC 连接（MySQL 实现）；内存实现返回 {@code null}。
     * W2 的 RunCommitter 用它在同一事务里写 checkpoint / usage_records。
     */
    Connection connection();

    /** 数据库当前时刻（MySQL: {@code SELECT NOW(6)}；内存: {@code Instant.now()}）。 */
    Instant now();

    /** 读 run 行；不存在返回 null。 */
    RunRecord findRun(String runId);

    /** 锁定并读取 run 行（MySQL: SELECT ... FOR UPDATE）；不存在返回 null。 */
    RunRecord lockRun(String runId);

    /**
     * 锁定 thread_index 行（I1 线程独占的第一步；MySQL: SELECT ... FOR UPDATE）。
     * 线程应由入口层先认领；行缺席时不创建占位行（由调用方的用户级
     * guard 锁兜底同用户串行）。
     */
    void lockThreadIndex(String threadId);

    /** 幂等建用户配额锁行并锁定（INSERT IGNORE + SELECT ... FOR UPDATE）。 */
    void lockUserGuard(String userId);

    /** 列出并锁定该线程的 occupying run（queued/running/paused/interrupted）。 */
    List<RunRecord> listOccupyingRunsByThread(String threadId);

    /** 列出并锁定该用户的 occupying run（配额计数用；读最新已提交行）。 */
    List<RunRecord> listOccupyingRunsByUser(String userId);

    /** 插入一条初始 queued 的 run（created_at/updated_at/queued_at 由库 NOW(6) 生成）。 */
    void insertRun(RunInsert run);

    /** 按 run_id 整行更新可变列（调用方必须先 lockRun；updated_at 由库 NOW(6) 生成）。 */
    void updateRun(RunRecord run);

    /**
     * 同事务递增 dispatch_seq 并写入 run.execute outbox（INSERT IGNORE）。
     * 返回确定性 event_id；等价于 {@link RunDispatch#enqueue(RunTx, String, long)}。
     */
    String enqueueDispatch(String runId, long delaySeconds);

    /**
     * fencing 批量追加事件：先校验 run 仍由该 lease 持有且 running，
     * 原子递增 last_seq 并返回连续 seq 列表（无空洞）。租约丢失抛
     * {@link RunLeaseLostException} 且不写任何行。
     */
    List<Long> appendEvents(String runId, String leaseOwner, long leaseEpoch, int attempt,
                            List<RunEventDraft> events);

    /** 插入一条 steer（调用方已锁定 run 行并完成计数）；返回自增 id。 */
    long insertSteer(String runId, String userId, String kind, String content);

    /** 统计未消费 steer 数。 */
    long countPendingSteers(String runId);

    /** 锁定并读取未消费 steer（MySQL: FOR UPDATE；W2 节点边界消费用）。 */
    List<RunSteer> lockPendingSteers(String runId, int limit);

    /** 标记 steer 已消费（consumed_at=NOW(6)）；返回受影响行数。 */
    int markSteersConsumed(List<Long> ids);

    /**
     * 单 run 事件水位裁剪（W4 §4.1）：行数超过 keep 时按 seq 最旧成批删除，
     * 返回被删最大 seq（未裁剪返回 0）；调用方同事务推进 runs.events_pruned_before_seq。
     */
    default int pruneRunEvents(String runId, int keep) {
        return 0;
    }

    /** 保存 run 输入快照（W4；与 insertRun 同事务）。 */
    default void insertRunInput(RunInput input) {
        throw new UnsupportedOperationException("run_inputs not supported");
    }

    /** 写入线程删除墓碑（INSERT IGNORE，幂等）。 */
    void insertThreadDeletion(String threadId);

    /** 线程是否存在删除墓碑（RunCommitter 事务前置条件）。 */
    boolean isThreadDeleted(String threadId);

    /**
     * 批量写入 usage_records（W2 §7.4：run 来源在 finish 事务内原子落库）。
     * 默认不支持（旧实现兼容）；Memory/MysqlRunStore 均实现。
     */
    default void insertUsageRecords(List<UsageRecordDraft> records) {
        if (records != null && !records.isEmpty()) {
            throw new UnsupportedOperationException("usage_records not supported");
        }
    }
}
