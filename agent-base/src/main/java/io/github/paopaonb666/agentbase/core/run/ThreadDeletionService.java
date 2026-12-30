package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.graph.Checkpointer;
import io.github.paopaonb666.agentbase.core.storage.CoreStore;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * 线程删除编排（W1，v3 §6.3）：
 * <ol>
 *   <li>{@code INSERT IGNORE thread_deletions} 写墓碑；</li>
 *   <li>锁定并逐个取消该线程的 occupying run（queued/running/paused/
 *       interrupted → cancelled，写 cancel_requested_at/ended_at/outcome）；</li>
 *   <li>删 {@code ab_thread_states}（含派生 {@code threadId@module} 键）与
 *       {@code thread_index}。</li>
 * </ol>
 * MySQL 实现经 {@link RunTx#connection()} 在同一个 RunStore 事务内完成 1–3
 * （墓碑先写、状态索引后删；提交前失败整体回滚）；内存实现因无 JDBC 连接，
 * 墓碑+取消在 RunStore 事务提交后调用 Checkpointer/CoreStore 删除状态/索引
 * （仅开发用，无崩溃恢复承诺）。
 *
 * <p>W2 的 RunCommitter 事务前置条件读墓碑表拒绝迟到提交；旧
 * {@code ThreadDataPurger} 路径应委托本服务（禁止绕过墓碑）。
 */
public final class ThreadDeletionService {

    private final RunStore runStore;
    private final Checkpointer checkpointer;
    private final CoreStore threadIndex;

    public ThreadDeletionService(RunStore runStore, Checkpointer checkpointer,
                                 CoreStore threadIndex) {
        this.runStore = Objects.requireNonNull(runStore, "runStore");
        this.checkpointer = checkpointer;
        this.threadIndex = threadIndex;
    }

    public ThreadDeletionResult deleteThread(String fullThreadId) {
        return deleteThread(fullThreadId, List.of());
    }

    /**
     * @param fullThreadId     完整线程 id（含模块前缀）
     * @param derivedThreadIds 需要一并删状态的派生键（如 {@code fullThreadId@module}；
     *                         不含 fullThreadId 本身）
     */
    public ThreadDeletionResult deleteThread(String fullThreadId,
                                             Collection<String> derivedThreadIds) {
        if (fullThreadId == null || fullThreadId.isEmpty()) {
            throw new IllegalArgumentException("threadId 不能为空");
        }
        List<String> stateKeys = new ArrayList<>();
        stateKeys.add(fullThreadId);
        if (derivedThreadIds != null) {
            for (String derived : derivedThreadIds) {
                if (derived != null && !derived.isEmpty() && !stateKeys.contains(derived)) {
                    stateKeys.add(derived);
                }
            }
        }
        boolean[] deletedInTx = {false};
        List<String> cancelled = runStore.inTransaction(tx -> {
            tx.insertThreadDeletion(fullThreadId);
            List<RunRecord> occupying = tx.listOccupyingRunsByThread(fullThreadId);
            Instant now = tx.now();
            List<String> cancelledIds = new ArrayList<>();
            for (RunRecord run : occupying) {
                if (!run.status().isOccupying()) {
                    continue;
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
                cancelledIds.add(run.runId());
            }
            Connection conn = tx.connection();
            if (conn != null) {
                deleteStateRows(conn, fullThreadId, stateKeys);
                deletedInTx[0] = true;
            }
            return cancelledIds;
        });
        if (!deletedInTx[0]) {
            if (checkpointer != null) {
                for (String key : stateKeys) {
                    checkpointer.deleteThread(key);
                }
            }
            if (threadIndex != null) {
                threadIndex.deleteThreadIndex(fullThreadId);
            }
        }
        return new ThreadDeletionResult(fullThreadId, cancelled);
    }

    private static void deleteStateRows(Connection conn, String fullThreadId,
                                        List<String> stateKeys) {
        try (PreparedStatement ps = conn.prepareStatement(
                "DELETE FROM ab_thread_states WHERE thread_id = ?")) {
            for (String key : stateKeys) {
                ps.setString(1, key);
                ps.addBatch();
            }
            ps.executeBatch();
        } catch (SQLException e) {
            if (e.getErrorCode() != 1146) {
                throw new IllegalStateException("thread deletion: 删除 ab_thread_states 失败", e);
            }
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "DELETE FROM thread_index WHERE thread_id = ?")) {
            ps.setString(1, fullThreadId);
            ps.executeUpdate();
        } catch (SQLException e) {
            if (e.getErrorCode() != 1146) {
                throw new IllegalStateException("thread deletion: 删除 thread_index 失败", e);
            }
        }
    }
}
