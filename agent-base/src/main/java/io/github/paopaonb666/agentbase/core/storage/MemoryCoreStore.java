package io.github.paopaonb666.agentbase.core.storage;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 进程内字典实现的基座存储：memory 后端（重启即丢）与测试用（对应
 * Python 侧 {@code memory_backend.py} 的 {@code CoreMemoryStore}）。
 */
public final class MemoryCoreStore implements CoreStore, CoreStore.ClaimOrGetAware {

    private final Map<String, ThreadIndexRecord> threads = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> plans = new ConcurrentHashMap<>();

    // ── 会话索引（thread_index；S1 线程作用域） ─────────────────────

    @Override
    public void upsertThreadIndex(ThreadIndexRecord entry) {
        threads.put(entry.threadId(), entry);
    }

    @Override
    public ThreadIndexRecord getThreadIndex(String threadId) {
        return threads.get(threadId);
    }

    @Override
    public List<ThreadIndexRecord> listThreadIndexes(String userId, String module, int limit) {
        List<ThreadIndexRecord> matched = new ArrayList<>();
        for (ThreadIndexRecord entry : threads.values()) {
            if (entry.userId().equals(userId) && (module == null || entry.module().equals(module))) {
                matched.add(entry);
            }
        }
        matched.sort(Comparator.comparingDouble(ThreadIndexRecord::updatedAt).reversed());
        int bound = Math.min(matched.size(), Math.max(1, limit));
        return new ArrayList<>(matched.subList(0, bound));
    }

    @Override
    public void deleteThreadIndex(String threadId) {
        threads.remove(threadId);
    }

    @Override
    public ThreadIndexRecord claimThreadIndex(ThreadIndexRecord entry) {
        // compute 对同一 key 原子：缺席插入 / 属主刷新 / 他人原样保留。
        AtomicReference<ThreadIndexRecord> authoritative = new AtomicReference<>();
        threads.compute(entry.threadId(), (threadId, current) -> {
            if (current == null) {
                authoritative.set(entry);
                return entry;
            }
            if (!current.userId().equals(entry.userId())) {
                authoritative.set(current);
                return current;
            }
            ThreadIndexRecord refreshed = new ThreadIndexRecord(
                    current.threadId(), current.userId(), current.module(),
                    current.title(), current.createdAt(), entry.updatedAt());
            authoritative.set(refreshed);
            return refreshed;
        });
        return authoritative.get();
    }

    @Override
    public ClaimResult claimOrGetThreadIndex(ThreadIndexRecord entry) {
        AtomicReference<ClaimResult> result = new AtomicReference<>();
        threads.compute(entry.threadId(), (threadId, current) -> {
            if (current == null) {
                result.set(new ClaimResult(entry, true));
                return entry;
            }
            if (!current.userId().equals(entry.userId())) {
                result.set(new ClaimResult(current, false));
                return current;
            }
            ThreadIndexRecord refreshed = new ThreadIndexRecord(
                    current.threadId(), current.userId(), current.module(),
                    current.title(), current.createdAt(), entry.updatedAt());
            result.set(new ClaimResult(refreshed, false));
            return refreshed;
        });
        return result.get();
    }

    // ── 计划快照（plan_snapshots；M10 跨轮延续） ────────────────────

    @Override
    public void savePlan(String threadId, String module, List<Map<String, Object>> tasks,
                         int cursor, int replans) {
        // 逐条浅拷贝任务 dict（对应 Python [dict(task) for task in tasks]）。
        List<Map<String, Object>> taskCopies = new ArrayList<>();
        for (Map<String, Object> task : tasks == null ? List.<Map<String, Object>>of() : tasks) {
            taskCopies.add(new LinkedHashMap<>(task));
        }
        Map<String, Object> snapshot = new LinkedHashMap<>();
        // 载荷与 Python get_plan 逐键一致：{thread_id, module, tasks, cursor, replans}。
        snapshot.put("thread_id", threadId);
        snapshot.put("module", module);
        snapshot.put("tasks", taskCopies);
        snapshot.put("cursor", cursor);
        snapshot.put("replans", replans);
        plans.put(threadId, snapshot);
    }

    @Override
    public Map<String, Object> getPlan(String threadId) {
        Map<String, Object> snapshot = plans.get(threadId);
        return snapshot == null ? null : new LinkedHashMap<>(snapshot);
    }

    @Override
    public void deletePlan(String threadId) {
        plans.remove(threadId);
    }

    // ── 会话消息树（message_nodes + tree_pointers；ADR-013 数据面） ────

    private final Map<String, Map<String, MessageNodeRecord>> nodes = new ConcurrentHashMap<>();
    private final Map<String, String> pointers = new ConcurrentHashMap<>();

    @Override
    public int nextNodeSeq(String threadId) {
        Map<String, MessageNodeRecord> threadNodes = nodes.get(threadId);
        int max = 0;
        if (threadNodes != null) {
            for (MessageNodeRecord node : threadNodes.values()) {
                max = Math.max(max, node.seq());
            }
        }
        return max + 1;
    }

    @Override
    public void appendNode(MessageNodeRecord node) {
        int seq = node.seq() > 0 ? node.seq() : nextNodeSeq(node.threadId());
        MessageNodeRecord stored = node.seq() > 0 ? node
                : new MessageNodeRecord(node.nodeId(), node.threadId(), node.parentId(),
                        node.role(), node.content(), node.contentJson(), node.toolCallsJson(),
                        node.toolCallId(), node.name(), node.status(), node.attachmentsJson(),
                        node.label(), node.starred(), node.archived(), node.createdAt(), seq,
                        node.deletedAt(), node.msgId());
        nodes.computeIfAbsent(node.threadId(), key -> new ConcurrentHashMap<>())
                .put(node.nodeId(), stored);
    }

    @Override
    public MessageNodeRecord getNode(String threadId, String nodeId) {
        Map<String, MessageNodeRecord> threadNodes = nodes.get(threadId);
        return threadNodes == null ? null : threadNodes.get(nodeId);
    }

    @Override
    public List<MessageNodeRecord> listNodes(String threadId, boolean includeDeleted) {
        Map<String, MessageNodeRecord> threadNodes = nodes.get(threadId);
        if (threadNodes == null) {
            return new ArrayList<>();
        }
        List<MessageNodeRecord> out = new ArrayList<>();
        for (MessageNodeRecord node : threadNodes.values()) {
            if (includeDeleted || !node.deleted()) {
                out.add(node);
            }
        }
        out.sort(Comparator.comparingInt(MessageNodeRecord::seq));
        return out;
    }

    @Override
    public List<MessageNodeRecord> listNodes(String threadId, boolean includeDeleted,
                                             int afterSeq, int limit) {
        List<MessageNodeRecord> all = listNodes(threadId, includeDeleted);
        List<MessageNodeRecord> out = new ArrayList<>();
        for (MessageNodeRecord node : all) {
            if (node.seq() > afterSeq) {
                out.add(node);
                if (limit > 0 && out.size() >= limit) {
                    break;
                }
            }
        }
        return out;
    }

    @Override
    public boolean updateNodeMeta(String threadId, String nodeId, String label,
                                  Boolean starred, Boolean archived) {
        Map<String, MessageNodeRecord> threadNodes = nodes.get(threadId);
        if (threadNodes == null || !threadNodes.containsKey(nodeId)) {
            return false;
        }
        if (label == null && starred == null && archived == null) {
            return true;
        }
        // 单线程锁内调用（树写锁），replace 原子性足够。
        MessageNodeRecord current = threadNodes.get(nodeId);
        String newLabel = label != null
                ? (label.length() > 120 ? label.substring(0, 120) : label) : current.label();
        boolean newStarred = starred != null ? starred : current.starred();
        boolean newArchived = archived != null ? archived : current.archived();
        threadNodes.put(nodeId, new MessageNodeRecord(
                current.nodeId(), current.threadId(), current.parentId(), current.role(),
                current.content(), current.contentJson(), current.toolCallsJson(),
                current.toolCallId(), current.name(), current.status(), current.attachmentsJson(),
                newLabel, newStarred, newArchived, current.createdAt(), current.seq(),
                current.deletedAt(), current.msgId()));
        return true;
    }

    @Override
    public int setNodesDeleted(String threadId, List<String> nodeIds, boolean deleted) {
        Map<String, MessageNodeRecord> threadNodes = nodes.get(threadId);
        if (threadNodes == null || nodeIds == null || nodeIds.isEmpty()) {
            return 0;
        }
        Double marker = deleted ? System.currentTimeMillis() / 1000.0 : null;
        int changed = 0;
        for (String nodeId : nodeIds) {
            MessageNodeRecord current = threadNodes.get(nodeId);
            if (current == null) {
                continue;
            }
            boolean deleting = deleted && !current.deleted();
            boolean restoring = !deleted && current.deleted();
            if (deleting || restoring) {
                threadNodes.put(nodeId, new MessageNodeRecord(
                        current.nodeId(), current.threadId(), current.parentId(), current.role(),
                        current.content(), current.contentJson(), current.toolCallsJson(),
                        current.toolCallId(), current.name(), current.status(),
                        current.attachmentsJson(), current.label(), current.starred(),
                        current.archived(), current.createdAt(), current.seq(), marker,
                        current.msgId()));
                changed++;
            }
        }
        return changed;
    }

    @Override
    public boolean setCurrentNode(String threadId, String nodeId) {
        if (nodeId == null) {
            pointers.remove(threadId);
        } else {
            pointers.put(threadId, nodeId);
        }
        return true;
    }

    @Override
    public String getCurrentNode(String threadId) {
        return pointers.get(threadId);
    }

    // ── outbox / task_idempotency（WP2 条目 23/24） ──────────────────

    private final Map<String, OutboxEvent> outbox = new ConcurrentHashMap<>();
    private final Map<String, TaskIdempotency> taskIdempotency = new ConcurrentHashMap<>();

    @Override
    public void insertOutboxEvent(OutboxEvent event) {
        insertOutboxEventIgnore(event);
    }

    @Override
    public void insertOutboxEventIgnore(OutboxEvent event) {
        outbox.putIfAbsent(event.eventId(), event);
    }

    @Override
    public List<OutboxEvent> listPendingOutbox(int limit) {
        List<OutboxEvent> pending = new ArrayList<>();
        for (OutboxEvent event : outbox.values()) {
            if ("pending".equals(event.status())) {
                pending.add(event);
            }
        }
        pending.sort(Comparator.comparingDouble(OutboxEvent::createdAt));
        return new ArrayList<>(pending.subList(0, Math.min(pending.size(), Math.max(1, limit))));
    }

    @Override
    public long countPendingOutboxEvents() {
        long count = 0;
        for (OutboxEvent event : outbox.values()) {
            if ("pending".equals(event.status())) {
                count++;
            }
        }
        return count;
    }

    @Override
    public void markOutboxPublished(String eventId) {
        outbox.computeIfPresent(eventId, (k, e) -> new OutboxEvent(e.eventId(), e.eventType(),
                e.payloadJson(), "published", e.attempts(), e.createdAt(), System.currentTimeMillis() / 1000.0));
    }

    @Override
    public void incrementOutboxAttempts(String eventId) {
        outbox.computeIfPresent(eventId, (k, e) -> new OutboxEvent(e.eventId(), e.eventType(),
                e.payloadJson(), e.status(), e.attempts() + 1, e.createdAt(), e.publishedAt()));
    }

    @Override
    public boolean claimTaskIdempotency(String taskId) {
        double now = System.currentTimeMillis() / 1000.0;
        return taskIdempotency.putIfAbsent(taskId,
                new TaskIdempotency(taskId, "pending", "", now, now)) == null;
    }

    @Override
    public void completeTaskIdempotency(String taskId, String status, String resultRef) {
        double now = System.currentTimeMillis() / 1000.0;
        taskIdempotency.computeIfPresent(taskId, (k, e) -> new TaskIdempotency(taskId,
                status == null ? "done" : status, resultRef == null ? "" : resultRef, e.createdAt(), now));
    }

    @Override
    public void releaseTaskIdempotency(String taskId) {
        taskIdempotency.computeIfPresent(taskId, (k, e) -> "pending".equals(e.status()) ? null : e);
    }

    @Override
    public TaskIdempotency getTaskIdempotency(String taskId) {
        return taskIdempotency.get(taskId);
    }

    @Override
    public void deleteNodesForThread(String threadId) {
        nodes.remove(threadId);
        pointers.remove(threadId);
    }

    /** 清空缓存（对应 Python aclose）。 */
    @Override
    public void close() {
        threads.clear();
        plans.clear();
        nodes.clear();
        pointers.clear();
    }
}
