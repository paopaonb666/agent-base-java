package io.github.paopaonb666.agentbase.memory.service;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.memory.embeddings.EmbeddingClient;
import io.github.paopaonb666.agentbase.memory.store.InMemoryMemoryStore;
import io.github.paopaonb666.agentbase.memory.store.Models;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 记忆审计保留期清理（WP2 条目 19）：purgeAudit 委托存储删除旧 ops/versions。 */
class MemoryServiceRetentionTest {

    private static EmbeddingClient neverEmbedder() {
        return new EmbeddingClient() {
            @Override public Integer dims() { return null; }
            @Override public List<List<Float>> embed(List<String> texts) { return null; }
            @Override public boolean probe() { return false; }
        };
    }

    @Test
    void purgeAuditDeletesOldOpsAndVersionsAndReturnsCounts() {
        InMemoryMemoryStore store = new InMemoryMemoryStore();
        store.recordOp(new Models.MemoryOp("old-op", "extract", "u1", "chat", "",
                Map.of(), "ok", "", 1, 100.0));
        store.recordOp(new Models.MemoryOp("new-op", "extract", "u1", "chat", "",
                Map.of(), "ok", "", 1, 500.0));
        store.recordVersion(new Models.MemoryVersion("old-v", "m1", "u1", "create",
                "旧", "", "active", 100.0));
        store.recordVersion(new Models.MemoryVersion("new-v", "m1", "u1", "update",
                "新", "旧", "active", 500.0));

        MemoryService service = new MemoryService(store, neverEmbedder(),
                Settings.load(Map.of(), null), null, null);
        Map<String, Object> purged = service.purgeAudit(300.0);
        assertEquals(1, purged.get("memory_ops"));
        assertEquals(1, purged.get("memory_versions"));
        assertEquals(List.of("new-op"), store.listOps("u1", 100).stream()
                .map(Models.MemoryOp::opId).toList());
        assertEquals(List.of("new-v"), store.listVersions("m1", 10).stream()
                .map(Models.MemoryVersion::versionId).toList());

        Map<String, Object> again = service.purgeAudit(300.0);
        assertEquals(0, again.get("memory_ops"));
        assertEquals(0, again.get("memory_versions"));
    }
}
