package io.github.paopaonb666.agentbase.core.storage.tree;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;

import io.github.paopaonb666.agentbase.core.ThreadId;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.RunConfig;
import io.github.paopaonb666.agentbase.core.storage.CoreStore;
import io.github.paopaonb666.agentbase.core.storage.MessageNodeRecord;
import io.github.paopaonb666.agentbase.extensions.redissvc.RedisService;

/**
 * 会话消息树的服务层（ADR-013 Java 对等移植，对应 Python {@code
 * storage/tree.py} 的有状态段落）：树写锁（Redis 分布式 / 进程内等价
 * 退化）、遗留线程迁移、分支物化、轮尾回写。
 *
 * <p>与 Python 的语义对齐面：
 * <ul>
 *   <li><b>树数据在 SQL（{@code message_nodes}/{@code tree_pointers}），
 *       树写锁在 Redis</b>（{@code lock:tree:{thread}}，10s 等待超时 →
 *       {@link TreeBusyError} → 路由层 503）；{@code REDIS_ENABLED=false}
 *       退化为进程内锁——两条路径<b>行为等价</b>（同超时同异常，审查
 *       P2-1 的 Java 侧实现直接按修复后语义落地）；</li>
 *   <li><b>迁移</b>（遗留线程首访）：无节点的线程从 checkpointer 快照
 *       一次性迁移生成根链；中途失败 best-effort 软删回滚本请求写入的
 *       节点——"有节点即认为已迁移"不会把半棵树固化成事实源（P2-2）；</li>
 *   <li><b>物化</b>（jump/分岔后）：按 parent 链重建消息列表整行覆盖
 *       checkpointer 快照——Java 的 checkpointer put 本就是快照级整行
 *       语义（无 langgraph 的 REMOVE_ALL 细节），旧 extra 通道保留；</li>
 *   <li><b>回写</b>（轮次完成后）：按 identityKey（role+content 对齐
 *       游标——Java 无消息 id 的判重退化，见 {@link TreeNodes} 类注释）
 *       从锚点起定位第一条未入库消息，追加 AI/tool 尾巴并<b>条件推进</b>
 *       指针（指针仍在本轮挂载点祖先链上才推——并发 jump 不被静默覆盖，
 *       P2-3）；索引行消亡（线程已删）自弃。</li>
 * </ul>
 */
public final class TreeService {

    private static final Logger LOG = LoggerFactory.getLogger(TreeService.class);

    /** 树写锁等待超时秒：超时抛 {@link TreeBusyError}（路由层 503）。 */
    public static final int TREE_LOCK_TIMEOUT_SECONDS = 10;
    /** 分布式锁兜底 TTL 秒（持有者崩溃后锁自动过期，防死锁）。 */
    public static final int TREE_LOCK_TTL_SECONDS = 60;

    /** 树写锁等待超时（另一写方持锁）；调用方映射 503。 */
    public static final class TreeBusyError extends RuntimeException {
        public TreeBusyError(String message) {
            super(message);
        }
    }

    /** 树操作的结构性错误（节点不存在 / 路径断裂）；路由层映射 404。 */
    public static final class TreeError extends IllegalArgumentException {
        public TreeError(String message) {
            super(message);
        }
    }

    /** 进程内锁注册表（REDIS_ENABLED=false 的退化路径；键=fullThreadId）。 */
    private static final ConcurrentHashMap<String, ReentrantLock> LOCAL_LOCKS =
            new ConcurrentHashMap<>();

    private TreeService() {
    }

    // ── 树写锁 ──────────────────────────────────────────────────────

    /**
     * 会话树写临界区：{@code redis} 在场用分布式锁（多 worker 串行），
     * 缺席退化进程内锁——两路径同超时同异常（10s → {@link TreeBusyError}）。
     * 用法：
     *
     * <pre>{@code
     * try (TreeService.Lock lock = TreeService.writeLock(redis, redis, fullThreadId)) {
     *     // 树写临界区
     * }  // release 在 close()；持有者崩溃由 TTL 兜底
     * }</pre>
     */
    public static Lock writeLock(RedisService redis, String fullThreadId) {
        return writeLock(redis, fullThreadId, TREE_LOCK_TTL_SECONDS,
                Math.max(1, TREE_LOCK_TTL_SECONDS * 1000L / 3));
    }

    /** 可注入 TTL/续租间隔的变体（测试用；默认 TTL/3 续租）。 */
    static Lock writeLock(RedisService redis, String fullThreadId, long ttlSeconds,
                          long renewIntervalMillis) {
        if (redis == null) {
            ReentrantLock local = LOCAL_LOCKS.computeIfAbsent(fullThreadId,
                    k -> new ReentrantLock());
            boolean acquired;
            try {
                acquired = local.tryLock(TREE_LOCK_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new TreeBusyError("会话正忙（另一写方持锁），请稍后再试");
            }
            if (!acquired) {
                throw new TreeBusyError("会话正忙（另一写方持锁），请稍后再试");
            }
            return () -> local.unlock();
        }
        String key = io.github.paopaonb666.agentbase.core.RedisKeys.treeLock(fullThreadId);
        String token = redis.acquireLock(key, ttlSeconds, TREE_LOCK_TIMEOUT_SECONDS);
        if (token == null) {
            throw new TreeBusyError("会话正忙（另一写方持锁），请稍后再试");
        }
        // T4：后台续租（默认 TTL/3）——慢盘迁移/物化拖过 TTL 时第二写方
        // 不得 SET NX 成功；续租失败（锁已易主）即停，瞬时异常继续重试
        // （R3-3）。
        java.util.concurrent.ScheduledExecutorService renewer =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread thread = new Thread(r, "tree-lock-renew");
                    thread.setDaemon(true);
                    return thread;
                });
        java.util.concurrent.ScheduledFuture<?> task = renewer.scheduleAtFixedRate(() -> {
            try {
                if (!redis.renewLock(key, token, ttlSeconds)) {
                    renewer.shutdownNow();
                }
            } catch (RuntimeException e) {
                LOG.warn("tree: 会话锁续租请求失败（下个心跳重试）", e);
            }
        }, renewIntervalMillis, renewIntervalMillis, TimeUnit.MILLISECONDS);
        return () -> {
            task.cancel(false);
            renewer.shutdownNow();
            try {
                redis.releaseLock(key, token);
            } catch (RuntimeException e) {
                LOG.warn("tree: 会话锁释放失败（TTL 兜底过期）", e);
            }
        };
    }

    /** 树写锁会话（close 即释放；实现必须幂等）。 */
    public interface Lock extends AutoCloseable {
        @Override
        void close();
    }

    // ── 遗留迁移 ────────────────────────────────────────────────────

    /**
     * 线程的存活节点集（调用方必须在树写锁内调用——并发首访双重迁移会产生
     * 双根链，审查 P1-2 的修复语义）：无节点的遗留线程从 checkpointer 快照
     * 一次性迁移生成根链；有节点直接返回。
     *
     * <p>迁移中途失败 best-effort 软删回滚本请求已写入的节点（P2-2）——
     * "有节点即认为已迁移"的幂等判定不能把半棵树固化成事实源。
     */
    public static List<MessageNodeRecord> ensureThreadTree(CoreStore store,
                                                           CompiledGraph graph,
                                                           RunConfig config,
                                                           String fullThreadId) {
        List<MessageNodeRecord> existing = store.listNodes(fullThreadId, false);
        if (existing != null && !existing.isEmpty()) {
            return existing;
        }
        GraphState snapshot = graph.getState(config);
        List<ChatMessage> raw = snapshot == null ? List.of() : snapshot.messages();
        String parentId = null;
        int seq = store.nextNodeSeq(fullThreadId);
        List<String> appended = new ArrayList<>();
        try {
            for (ChatMessage message : raw) {
                if (message instanceof SystemMessage) {
                    continue; // 注入段不落树（树只存对话面）
                }
                MessageNodeRecord node = TreeNodes.fromChatMessage(message, fullThreadId,
                        parentId, seq);
                if (node == null) {
                    continue;
                }
                store.appendNode(node);
                appended.add(node.nodeId());
                parentId = node.nodeId();
                seq++;
            }
        } catch (RuntimeException e) {
            LOG.warn("tree: 遗留迁移中途失败，回滚半成品（{} 节点）", appended.size(), e);
            for (int i = appended.size() - 1; i >= 0; i--) {
                try {
                    store.setNodesDeleted(fullThreadId, List.of(appended.get(i)), true);
                } catch (RuntimeException rollbackFailure) {
                    LOG.warn("tree: 迁移回滚删除失败（node={}）", appended.get(i), rollbackFailure);
                }
            }
            throw e;
        }
        if (parentId != null) {
            store.setCurrentNode(fullThreadId, parentId);
        }
        List<MessageNodeRecord> nodes = store.listNodes(fullThreadId, false);
        return nodes == null ? List.of() : nodes;
    }

    // ── 分支物化 ────────────────────────────────────────────────────

    /**
     * 把树路径物化进 checkpointer（目标分支的执行缓存）：按节点重建消息
     * 列表（注入段与 extra 通道保留）整行覆盖。同分支续聊时消息内容一致，
     * 重建无副作用（put 幂等）；切分支后 state 被替换为目标分支——
     * checkpointer 保持"活跃路径的执行缓存"定位，历史快照不可变语义由
     * put 的整行覆盖语义承接（Java 快照只有最新一行，无 langgraph 的
     * checkpoint 版本链）。
     */
    public static void materializeBranch(CoreStore store, CompiledGraph graph,
                                         RunConfig config, String fullThreadId,
                                         List<MessageNodeRecord> pathNodes) {
        GraphState snapshot = graph.getState(config);
        Map<String, Object> extra = new LinkedHashMap<>();
        if (snapshot != null) {
            extra.putAll(snapshot.extra());
            // v3 §2.3：树物化重建状态时清 run 游标（物化后的历史不属于任何在途 run）。
            extra.remove(io.github.paopaonb666.agentbase.core.run.RunCursor.EXTRA_KEY);
        }
        List<ChatMessage> rebuilt = new ArrayList<>();
        for (MessageNodeRecord node : pathNodes) {
            ChatMessage message = TreeNodes.toChatMessage(node);
            if (message != null) {
                rebuilt.add(message);
            }
        }
        graph.putState(config, new GraphState(rebuilt, extra));
    }

    // ── 轮尾回写 ────────────────────────────────────────────────────

    /**
     * 轮次完成后的尾部回写（捕获钩子调用；幂等）：从 {@code afterNodeId}
     * 锚点（或指针叶子）起按 identityKey 对齐快照消息与树路径——第一条
     * 不匹配处即待追加尾部；追加 AI/tool 尾巴后<b>条件推进</b>指针（指针
     * 已离开本轮挂载点祖先链时不推——并发 jump 不被静默覆盖，P2-3）。
     *
     * @return 本轮真实叶子节点 id；回写自弃（锚点丢失/无锚点且快照与树完
     *         全对不上/索引行消亡）时返回 null 或当前指针（调用方不重试，
     *         下轮物化自愈）
     */
    public static String appendTurnTail(CoreStore store, String fullThreadId,
                                        List<ChatMessage> messages, String afterNodeId) {
        // 索引行消亡（线程已删）则不再回写：删除与树写锁之间没有全局串行
        // ——不设这道闸，钩子会在删除完成后把节点追加回已销毁的会话。
        if (store.getThreadIndex(fullThreadId) == null) {
            LOG.info("tree: 会话 {} 已删除，跳过尾部回写", fullThreadId);
            return null;
        }
        List<MessageNodeRecord> nodes = store.listNodes(fullThreadId, false);
        Map<String, List<MessageNodeRecord>> children = TreeNodes.childrenIndex(nodes);
        String anchorId = afterNodeId;
        if (anchorId == null) {
            String pointer = store.getCurrentNode(fullThreadId);
            anchorId = pointer;
        }
        List<MessageNodeRecord> path;
        try {
            path = anchorId == null ? List.of() : TreeNodes.buildPath(nodes, anchorId);
        } catch (TreeNodes.TreeError e) {
            LOG.warn("tree: 回写锚点丢失（after={}），跳过尾部追加", afterNodeId);
            return store.getCurrentNode(fullThreadId);
        }
        // 对齐游标：匹配域 = **锚点祖先链 ∪ 锚点子树**（不是全树——Java 无
        // 消息 id、identityKey 是 role+content，mock 轮换文案等场景下兄弟
        // 分支会出现同文本节点，全树池会误配导致尾巴漏追加；锚点子树涵盖了
        // 幂等重放的已回写尾巴——尾巴总在锚点的延续链上，兄弟分支不在其中，
        // 语义比 Python 的全树 by_msg_id 匹配更保守但两类场景都正确）。
        Map<String, String> identityToNode = new LinkedHashMap<>();
        for (MessageNodeRecord node : path) {
            identityToNode.putIfAbsent(TreeNodes.identityKey(node), node.nodeId());
        }
        Set<String> anchorSubtree = subtreeIds(nodes, anchorId);
        for (MessageNodeRecord node : nodes) {
            if (anchorSubtree.contains(node.nodeId())) {
                identityToNode.putIfAbsent(TreeNodes.identityKey(node), node.nodeId());
            }
        }
        String parentId = anchorId;
        List<ChatMessage> pending = new ArrayList<>();
        boolean matchedAny = false;
        for (ChatMessage message : messages) {
            if (message instanceof SystemMessage) {
                continue;
            }
            String matched = identityToNode.get(TreeNodes.identityKey(message));
            if (matched != null) {
                parentId = matched;
                pending.clear();
                matchedAny = true;
                continue;
            }
            pending.add(message);
        }
        if (pending.isEmpty()) {
            // 本轮没有新消息（重复回调 / 审批恢复的重叠已覆盖）。
            return parentId;
        }
        if (anchorId == null && !matchedAny && !nodes.isEmpty()) {
            // 无锚点且快照与树完全对不上（树被并发改动/恢复后状态错位）：
            // 全量追加会造出第二棵根链污染树——放弃本次回写，下轮物化自愈。
            LOG.warn("tree: 回写无锚点且快照与树不匹配，跳过尾部追加（下轮物化自愈）");
            return store.getCurrentNode(fullThreadId);
        }
        int seq = store.nextNodeSeq(fullThreadId);
        // 挂载点祖先链在追加前取（追加循环推进 parentId，循环后再算就把
        // 新节点误当挂载点——P2-3 修复语义）。
        java.util.Set<String> mountChain = new java.util.HashSet<>();
        try {
            for (MessageNodeRecord n : TreeNodes.buildPath(nodes, parentId)) {
                mountChain.add(n.nodeId());
            }
        } catch (TreeNodes.TreeError e) {
            mountChain = java.util.Collections.emptySet();
        }
        String leaf = parentId;
        for (ChatMessage message : pending) {
            MessageNodeRecord node = TreeNodes.fromChatMessage(message, fullThreadId,
                    parentId, seq);
            if (node == null) {
                continue;
            }
            store.appendNode(node);
            parentId = node.nodeId();
            seq++;
            leaf = node.nodeId();
        }
        if (leaf != null) {
            String pointer = store.getCurrentNode(fullThreadId);
            boolean advance = mountChain.isEmpty()
                    || pointer == null
                    || mountChain.contains(pointer);
            if (advance) {
                store.setCurrentNode(fullThreadId, leaf);
            } else {
                LOG.info("tree: 指针已离开本轮分支（并发 jump），回写不推进指针");
            }
        }
        return leaf;
    }

    /** 以 rootId 为根的子树节点 id 集合（含根；只算传入节点集内的）。 */
    private static Set<String> subtreeIds(List<MessageNodeRecord> nodes, String rootId) {
        Map<String, List<MessageNodeRecord>> children = TreeNodes.childrenIndex(nodes);
        Set<String> ids = new java.util.HashSet<>();
        List<String> stack = new ArrayList<>();
        stack.add(rootId);
        while (!stack.isEmpty()) {
            String current = stack.remove(stack.size() - 1);
            ids.add(current);
            List<MessageNodeRecord> kids = children.get(current);
            if (kids != null) {
                for (MessageNodeRecord child : kids) {
                    stack.add(child.nodeId());
                }
            }
        }
        return ids;
    }

    /** 捕获钩子的树上下文：叶子 + 祖先链（摘要先近后远的查找序）。 */
    public static Map<String, Object> turnContext(CoreStore store, String fullThreadId,
                                                  String leafNodeId) {
        List<MessageNodeRecord> nodes = store.listNodes(fullThreadId, false);
        List<String> ancestors = new ArrayList<>();
        try {
            List<MessageNodeRecord> path = TreeNodes.buildPath(nodes, leafNodeId);
            for (int i = path.size() - 2; i >= 0; i--) {
                ancestors.add(path.get(i).nodeId());
            }
        } catch (TreeNodes.TreeError ignored) {
            // 叶子不可达（指针漂移）：空祖先链，摘要退回线程口径。
        }
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("leaf", leafNodeId);
        context.put("ancestors", ancestors);
        return context;
    }

    /** fullThreadId 的便捷构造（模块:原始 id → 命名空间形态）。 */
    public static String fullThreadId(String module, String rawThreadId) {
        return new ThreadId(module, rawThreadId).toString();
    }
}
