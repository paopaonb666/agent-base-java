package io.github.paopaonb666.agentbase.core.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 保留期清理候选枚举（perf B2）：{@code listIdleThreads} 按 updated_at
 * 升序（最久未活跃优先）、limit 封顶、内存后端恒空。
 */
class CoreStoreRetentionTest {

    @TempDir
    Path tempDir;

    @Test
    void sqliteListsIdleThreadsOldestFirstWithLimit() {
        try (SqliteCoreStore store = new SqliteCoreStore(
                tempDir.resolve("retention.db").toString())) {
            store.upsertThreadIndex(new ThreadIndexRecord(
                    "chat:old2", "u1", "chat", "t", 100.0, 200.0));
            store.upsertThreadIndex(new ThreadIndexRecord(
                    "chat:old1", "u1", "chat", "t", 100.0, 100.0));
            store.upsertThreadIndex(new ThreadIndexRecord(
                    "chat:tie", "u1", "chat", "t", 100.0, 100.0));
            store.upsertThreadIndex(new ThreadIndexRecord(
                    "chat:fresh", "u1", "chat", "t", 100.0, 1000.0));

            assertEquals(List.of("chat:old1", "chat:tie", "chat:old2"),
                    store.listIdleThreads(500.0, 10));
            assertEquals(List.of("chat:old1"), store.listIdleThreads(500.0, 1));
            assertEquals(List.of("chat:old1"), store.listIdleThreads(500.0, 0),
                    "limit 下限为 1");
            assertTrue(store.listIdleThreads(50.0, 10).isEmpty());

            store.deleteThreadIndex("chat:old1");
            assertEquals(List.of("chat:tie", "chat:old2"), store.listIdleThreads(500.0, 10));
        }
    }

    @Test
    void memoryBackendHasNothingToPurge() {
        try (MemoryCoreStore store = new MemoryCoreStore()) {
            store.upsertThreadIndex(new ThreadIndexRecord(
                    "chat:old", "u1", "chat", "t", 100.0, 100.0));
            assertTrue(store.listIdleThreads(System.currentTimeMillis() / 1000.0 + 86400.0, 10)
                    .isEmpty());
        }
    }
}
