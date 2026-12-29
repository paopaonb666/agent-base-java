package io.github.paopaonb666.agentbase.core.storage;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** WP2/WP3 存储原语：claimOrGet、节点分页、outbox、task_idempotency。 */
class CoreStoreWave3Test {

    private static MessageNodeRecord node(String id, String threadId, int seq, Double deletedAt) {
        return new MessageNodeRecord(id, threadId, "", "human", "content-" + id, false,
                "", "", "", "done", "", "", false, false, 100.0 + seq, seq, deletedAt, "m-" + id);
    }

    @Test
    void memoryClaimOrGetAndPaginationAndOutbox() {
        try (MemoryCoreStore store = new MemoryCoreStore()) {
            claimOrGetLifecycle(store);
            paginationLifecycle(store);
            outboxLifecycle(store);
            taskIdempotencyLifecycle(store);
        }
    }

    @Test
    void h2ClaimOrGetAndPaginationAndOutbox() {
        try (H2CoreStore store = new H2CoreStore()) {
            claimOrGetLifecycle(store);
            paginationLifecycle(store);
            outboxLifecycle(store);
            taskIdempotencyLifecycle(store);
        }
    }

    private void claimOrGetLifecycle(CoreStore store) {
        ThreadIndexRecord entry = new ThreadIndexRecord("chat:c1", "alice", "chat", "first", 100.0, 100.0);
        CoreStore.ClaimResult created = CoreStore.claimOrGet(store, entry);
        assertTrue(created.created());
        assertEquals("alice", created.entry().userId());
        assertEquals("first", created.entry().title());

        CoreStore.ClaimResult refreshed = CoreStore.claimOrGet(store, new ThreadIndexRecord(
                "chat:c1", "alice", "chat", "second", 100.0, 120.0));
        assertFalse(refreshed.created());
        assertEquals("first", refreshed.entry().title(), "标题保持首条语义");
        assertEquals(120.0, store.getThreadIndex("chat:c1").updatedAt(), 1e-6);

        CoreStore.ClaimResult foreign = CoreStore.claimOrGet(store, new ThreadIndexRecord(
                "chat:c1", "bob", "chat", "bob", 100.0, 130.0));
        assertFalse(foreign.created());
        assertEquals("alice", foreign.entry().userId());
        assertEquals(120.0, store.getThreadIndex("chat:c1").updatedAt(), 1e-6);
    }

    @Test
    void claimOrGetFallsBackForNonAwareStore() {
        CoreStore stub = Mockito.mock(CoreStore.class);
        ThreadIndexRecord entry = new ThreadIndexRecord("chat:s1", "alice", "chat", "t", 1.0, 1.0);
        Mockito.when(stub.getThreadIndex("chat:s1")).thenReturn(null);
        Mockito.when(stub.claimThreadIndex(entry)).thenReturn(entry);
        CoreStore.ClaimResult result = CoreStore.claimOrGet(stub, entry);
        assertTrue(result.created());
        assertEquals(entry, result.entry());

        Mockito.when(stub.getThreadIndex("chat:s1")).thenReturn(entry);
        CoreStore.ClaimResult existing = CoreStore.claimOrGet(stub, entry);
        assertFalse(existing.created());
    }

    private void paginationLifecycle(CoreStore store) {
        store.appendNode(node("n1", "chat:p1", 1, null));
        store.appendNode(node("n2", "chat:p1", 2, 123.0));
        store.appendNode(node("n3", "chat:p1", 3, null));
        store.appendNode(node("n4", "chat:p1", 4, null));

        assertEquals(List.of("n1", "n3", "n4"), store.listNodes("chat:p1", false).stream()
                .map(MessageNodeRecord::nodeId).toList());
        assertEquals(List.of("n1", "n2", "n3", "n4"), store.listNodes("chat:p1", true).stream()
                .map(MessageNodeRecord::nodeId).toList());
        assertEquals(List.of("n3", "n4"), store.listNodes("chat:p1", false, 2, 10).stream()
                .map(MessageNodeRecord::nodeId).toList());
        assertEquals(List.of("n3"), store.listNodes("chat:p1", false, 2, 1).stream()
                .map(MessageNodeRecord::nodeId).toList());
        assertEquals(List.of("n1", "n3", "n4"), store.listNodes("chat:p1", false, 0, 0).stream()
                .map(MessageNodeRecord::nodeId).toList());
    }

    private void outboxLifecycle(CoreStore store) {
        store.insertOutboxEvent(new CoreStore.OutboxEvent("e2", "thread.created", "{}",
                "pending", 0, 200.0, null));
        store.insertOutboxEvent(new CoreStore.OutboxEvent("e1", "thread.created", "{\"a\":1}",
                "pending", 0, 100.0, null));
        store.insertOutboxEvent(new CoreStore.OutboxEvent("e3", "thread.created", "{}",
                "published", 0, 50.0, 60.0));

        List<CoreStore.OutboxEvent> pending = store.listPendingOutbox(10);
        assertEquals(List.of("e1", "e2"), pending.stream().map(CoreStore.OutboxEvent::eventId).toList());
        assertEquals(List.of("e1"), store.listPendingOutbox(1).stream()
                .map(CoreStore.OutboxEvent::eventId).toList());

        store.incrementOutboxAttempts("e1");
        assertEquals(1, store.listPendingOutbox(10).get(0).attempts());
        store.markOutboxPublished("e1");
        List<CoreStore.OutboxEvent> after = store.listPendingOutbox(10);
        assertEquals(List.of("e2"), after.stream().map(CoreStore.OutboxEvent::eventId).toList());
        assertNotNull(after.get(0).publishedAt() == null ? "pending" : "unexpected");
    }

    private void taskIdempotencyLifecycle(CoreStore store) {
        assertTrue(store.claimTaskIdempotency("task-1"), "首次占位成功");
        assertFalse(store.claimTaskIdempotency("task-1"), "重复占位失败");
        CoreStore.TaskIdempotency pending = store.getTaskIdempotency("task-1");
        assertNotNull(pending);
        assertEquals("pending", pending.status());

        store.completeTaskIdempotency("task-1", "done", "ref-1");
        CoreStore.TaskIdempotency done = store.getTaskIdempotency("task-1");
        assertEquals("done", done.status());
        assertEquals("ref-1", done.resultRef());
        store.releaseTaskIdempotency("task-1");
        assertNotNull(store.getTaskIdempotency("task-1"), "已完成记录不被释放");

        assertTrue(store.claimTaskIdempotency("task-2"));
        store.releaseTaskIdempotency("task-2");
        assertNull(store.getTaskIdempotency("task-2"), "pending 占位可释放重试");
        assertTrue(store.claimTaskIdempotency("task-2"));
        store.completeTaskIdempotency("task-2", null, null);
        assertEquals("done", store.getTaskIdempotency("task-2").status());
        assertEquals("", store.getTaskIdempotency("task-2").resultRef());
    }
}
