package io.github.paopaonb666.agentbase.core.storage;

import java.util.List;
import java.util.Map;

/**
 * 基座自有存储：线程索引（thread_index）+ 计划快照（plan_snapshots），
 * 与记忆子系统无关（对应 Python 侧 {@code core/storage/protocol.py} 的
 * {@code ThreadIndexRepo} / {@code PlanRepo} / {@code CoreStore} 三个协议
 * ——Java 无结构化类型，合并为一个接口）。
 *
 * <p>设计依据（移植 protocol.py 注释）：线程元数据自管——invoke 时
 * upsert（属主/模块/标题/更新时间），线程端点的列表与属主校验改查该表，
 * 不再全表扫描 checkpointer，也不再向任意用户返回全库线程列表；计划快照
 * 让 plan 检查端点读表而非图状态——chat 轮穿插不再重置计划。这两张表在
 * {@code MEMORY_ENABLED=false} 时仍然要工作。
 *
 * <p>SQL 实现用"整行覆盖式 upsert"（sqlite {@code INSERT OR REPLACE} /
 * MySQL {@code REPLACE INTO}，同为删旧插新的原子语义）。
 */
public interface CoreStore extends AutoCloseable {

    // ── 会话索引（thread_index；S1 线程作用域的数据面） ─────────────

    /** upsert 一行会话索引（整行覆盖）。 */
    void upsertThreadIndex(ThreadIndexRecord entry);

    /** 读取会话索引；缺席返回 null。 */
    ThreadIndexRecord getThreadIndex(String threadId);

    /**
     * 列出某用户的会话索引，按 updated_at 降序（{@code module} 传 null
     * 表示不过滤模块；{@code limit} 下限为 1）。
     */
    List<ThreadIndexRecord> listThreadIndexes(String userId, String module, int limit);

    /** 删除会话索引行。 */
    void deleteThreadIndex(String threadId);

    /**
     * 列出最后活跃时间早于 {@code olderThan}（epoch 秒）的线程 id，
     * 按 updated_at 升序（最久未活跃优先），最多 {@code limit} 条——
     * 保留期清理（perf B2）的候选枚举。内存后端返回空表（进程内数据
     * 随进程消亡，无需清理）。
     */
    default List<String> listIdleThreads(double olderThan, int limit) {
        return List.of();
    }

    /**
     * 原子认领（对应 Python {@code claim_thread_index}）：缺席则按
     * {@code entry} 插入；在席且属主一致则仅刷新 {@code updatedAt}
     * （标题保持首条语义）；在席但属主不一致则**不改动**。返回权威行
     * ——调用方比较 {@code userId} 判定越权（invoke 端点的 P0 属主校验
     * 与并发首发抢占都收敛在这一个原语里）。
     */
    ThreadIndexRecord claimThreadIndex(ThreadIndexRecord entry);

    // ── 计划快照（plan_snapshots；M10 跨轮延续的数据面） ────────────

    /** upsert 计划快照；{@code tasks} 是任务 dict 清单（实现方自行 JSON 化）。 */
    void savePlan(String threadId, String module, List<Map<String, Object>> tasks,
                  int cursor, int replans);

    /**
     * 读取快照：{@code {thread_id, module, tasks: List&lt;Map&gt;, cursor: int,
     * replans: int}}（与 Python get_plan 逐键一致）；缺席返回 null。损坏的
     * tasks_json 按空清单处理（宽容语义，对应 Python json.loads 失败 → {@code []}）。
     */
    Map<String, Object> getPlan(String threadId);

    /** 删除快照。 */
    void deletePlan(String threadId);

    // ── 会话消息树（message_nodes + tree_pointers；ADR-013 数据面） ────

    /**
     * 线程内的下一个节点序号（MAX(seq)+1；树写锁内调用，天然无竞态）。
     */
    int nextNodeSeq(String threadId);

    /** 追加一个树节点（{@code node.seq} 为 0 时实现方自行分配下一序号）。 */
    void appendNode(MessageNodeRecord node);

    /** 读取单个节点；缺席返回 null。 */
    MessageNodeRecord getNode(String threadId, String nodeId);

    /**
     * 列出线程的全部节点，按 {@code seq} 升序；默认只算存活节点
     * （{@code includeDeleted=true} 时软删节点也返回——前端"已删除"
     * 分组与恢复入口的数据面）。
     */
    List<MessageNodeRecord> listNodes(String threadId, boolean includeDeleted);

    /**
     * 按需更新维护元数据（重命名/星标/归档）；null 的字段不动。
     * 返回是否存在该节点。
     */
    boolean updateNodeMeta(String threadId, String nodeId, String label,
                           Boolean starred, Boolean archived);

    /** 子树软删 / 恢复：{@code deleted=true} 打标，false 清标。返回受影响行数。 */
    int setNodesDeleted(String threadId, List<String> nodeIds, boolean deleted);

    /**
     * 更新会话的活跃叶子指针（tree_pointers 表；树写操作在锁内调用）。
     * {@code nodeId} 为 null 时删除指针行。恒返回 true（对齐 Python 语义）。
     */
    boolean setCurrentNode(String threadId, String nodeId);

    /** 读取活跃叶子指针；缺席返回 null。 */
    String getCurrentNode(String threadId);

    /** 删除线程的全部树节点与指针（会话删除级联）。 */
    void deleteNodesForThread(String threadId);

    /** 释放底层资源（连接/池；字典实现清空缓存）。 */
    @Override
    void close();
}
