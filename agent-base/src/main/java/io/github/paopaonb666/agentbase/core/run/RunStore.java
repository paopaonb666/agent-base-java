package io.github.paopaonb666.agentbase.core.run;

import java.util.List;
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

    /** 按 seq 升序读取 seq > afterSeq 的事件，最多 limit 条（W4 回放用）。 */
    List<RunEventRecord> listEvents(String runId, long afterSeq, int limit);

    /** 未消费 steer（按 id 升序）。 */
    List<RunSteer> listPendingSteers(String runId, int limit);

    /** 全部 outbox 行（按 created_at, event_id 升序；W1 测试/W3 观测用）。 */
    List<RunOutboxEvent> listOutboxEvents();

    boolean isThreadDeleted(String threadId);

    @Override
    void close();
}
