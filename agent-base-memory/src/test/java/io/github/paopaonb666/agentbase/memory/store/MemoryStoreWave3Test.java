package io.github.paopaonb666.agentbase.memory.store;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** WP2 条目 13/14/99/101：批量写、listBlocksFor 与审计 offset/时间窗下推。 */
class MemoryStoreWave3Test {

    @Test
    void inMemoryBatchWritesAndAuditPaging() {
        try (InMemoryMemoryStore store = new InMemoryMemoryStore()) {
            exercise(store);
        }
    }

    @Test
    void h2BatchWritesAndAuditPaging() {
        try (H2MemoryStore store = new H2MemoryStore()) {
            exercise(store);
        }
    }

    private static void exercise(MemoryStore store) {
        List<Models.MemoryRecord> records = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            records.add(new Models.MemoryRecord("m" + i, "alice", "chat", "semantic",
                    "content-" + i, List.of("t"), null, null, 0.5, "active", "",
                    List.of(), 100.0 + i, 100.0 + i, null, 0));
        }
        store.upsertMemories(records);
        for (int i = 0; i < 3; i++) {
            Models.MemoryRecord loaded = store.getMemory("m" + i);
            assertNotNull(loaded, "m" + i);
            assertEquals("content-" + i, loaded.content());
            assertEquals(List.of("t"), loaded.tags());
        }

        store.putChunks(List.of(
                new Models.DocChunk("c1", "f1", "t1", "alice", "chat", 0, "第一段"),
                new Models.DocChunk("c2", "f1", "t1", "alice", "chat", 1, "第二段"),
                new Models.DocChunk("c3", "f1", "t1", "alice", "chat", 2, "第三段")));
        assertEquals(3, store.listChunks("alice", null, "f1", 10).size());

        store.upsertBlock(new Models.MemoryBlock("alice", "*", "persona", "全局", 2000, 1, 1.0));
        store.upsertBlock(new Models.MemoryBlock("alice", "chat", "human", "模块", 2000, 1, 1.0));
        store.upsertBlock(new Models.MemoryBlock("bob", "chat", "human", "他人", 2000, 1, 1.0));
        List<Models.MemoryBlock> blocks = store.listBlocksFor("alice", "chat");
        assertEquals(2, blocks.size());
        assertEquals("persona", blocks.get(0).label());
        assertEquals("human", blocks.get(1).label());

        List<Models.MemoryOp> ops = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            ops.add(new Models.MemoryOp("op" + i, "manual", "alice", "chat", "t1",
                    new LinkedHashMap<>(), "ok", "", i, 1000.0 + i));
        }
        store.recordOps(ops);
        List<Models.MemoryOp> all = store.listOps("alice", "t1", null, null, 0, 10);
        assertEquals(List.of("op3", "op2", "op1", "op0"),
                all.stream().map(Models.MemoryOp::opId).toList());
        List<Models.MemoryOp> window = store.listOps("alice", "t1", 1001.0, 1002.0, 0, 10);
        assertEquals(List.of("op2", "op1"),
                window.stream().map(Models.MemoryOp::opId).toList());
        List<Models.MemoryOp> page = store.listOps("alice", "t1", null, null, 1, 2);
        assertEquals(List.of("op2", "op1"),
                page.stream().map(Models.MemoryOp::opId).toList());
        assertTrue(store.listOps("alice", "t1", 2000.0, null, 0, 10).isEmpty());
    }
}
