package io.github.paopaonb666.agentbase.core;

import io.github.paopaonb666.agentbase.core.storage.MessageNodeRecord;
import io.github.paopaonb666.agentbase.core.storage.tree.TreeService;

import java.util.ArrayList;
import java.util.List;

/**
 * 删除一个线程的全部数据（DELETE 端点与保留期清理 {@code thread_retention}
 * 共用的唯一收口，对应 Python {@code core/threads.py::purge_thread_data}）。
 *
 * <p>顺序（全部在会话树写锁内）：
 * <ol>
 *   <li>先拿树锁——{@link TreeService.TreeBusyError} 时一行都不删；</li>
 *   <li>删 checkpointer（含 supervisor 派生键）、附件、消息树与指针、计划快照、
 *       记忆级联（滚动摘要与知识库分块；跨会话记忆保留）；</li>
 *   <li>索引行最后删——前面任一步失败时索引行仍在，保留期清理下一轮仍能
 *       找到该线程并幂等重试。</li>
 * </ol>
 */
public final class ThreadDataPurger {

    private ThreadDataPurger() {}

    /** 删除线程全部数据；返回收集到的树节点 id（供审计/测试）。 */
    public static List<String> purge(AgentRuntime runtime, String fullThreadId) {
        if (runtime.checkpointer() == null) {
            throw new IllegalStateException(
                    "checkpointer 未装配，无法删除线程数据：" + fullThreadId);
        }
        List<String> treeNodeIds = new ArrayList<>();
        try (TreeService.Lock ignored = TreeService.writeLock(runtime.redis(), fullThreadId)) {
            runtime.checkpointer().deleteThread(fullThreadId);
            for (String moduleName : runtime.modules().keySet()) {
                runtime.checkpointer().deleteThread(fullThreadId + "@" + moduleName);
            }
            if (runtime.fileStore() != null) {
                runtime.fileStore().deleteForThread(fullThreadId);
            }
            var threadIndex = runtime.threadIndex();
            if (threadIndex != null) {
                for (MessageNodeRecord node : threadIndex.listNodes(fullThreadId, false)) {
                    treeNodeIds.add(node.nodeId());
                }
                threadIndex.deleteNodesForThread(fullThreadId);
                threadIndex.deletePlan(fullThreadId);
            }
            var memory = runtime.memory();
            if (memory != null) {
                memory.purgeThread(fullThreadId);
            }
            if (threadIndex != null) {
                threadIndex.deleteThreadIndex(fullThreadId);
            }
        }
        return treeNodeIds;
    }
}
