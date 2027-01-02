package io.github.paopaonb666.agentbase.memory.store;

import io.github.paopaonb666.agentbase.core.security.Identity;
import io.github.paopaonb666.agentbase.core.security.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class TenantScopedMemoryStoreTest {

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    @Test
    void tenantScopedStoreIsolatesMemoriesBlocksAndErase() {
        TenantScopedMemoryStore store = new TenantScopedMemoryStore(new InMemoryMemoryStore());
        TenantContext.set(new Identity("t1", "u1", Set.of("user"), Set.of(), "hmac"));
        store.upsertMemory(new Models.MemoryRecord("m1", "u1", "chat", "semantic", "tenant1 secret"));
        store.upsertBlock(new Models.MemoryBlock("u1", "chat", "persona", "p1"));
        assertEquals(1, store.listMemories("u1", null, true, null, null, 10, false).size());
        assertEquals(1, store.listAllBlocks("u1").size());

        TenantContext.set(new Identity("t2", "u1", Set.of("user"), Set.of(), "hmac"));
        assertEquals(0, store.listMemories("u1", null, true, null, null, 10, false).size());
        assertEquals(0, store.listAllBlocks("u1").size());
        store.upsertMemory(new Models.MemoryRecord("m2", "u1", "chat", "semantic", "tenant2"));
        assertEquals(1, store.listMemories("u1", null, true, null, null, 10, false).size());

        TenantContext.set(new Identity("t1", "u1", Set.of("user"), Set.of(), "hmac"));
        assertTrue(store.deleteAllForUser("u1") >= 1);
        assertEquals(0, store.listMemories("u1", null, true, null, null, 10, false).size());

        TenantContext.set(new Identity("t2", "u1", Set.of("user"), Set.of(), "hmac"));
        assertEquals(1, store.listMemories("u1", null, true, null, null, 10, false).size());
    }

    @Test
    void defaultTenantRemainsUnscoped() {
        TenantScopedMemoryStore store = new TenantScopedMemoryStore(new InMemoryMemoryStore());
        TenantContext.set(Identity.defaultIdentity());
        store.upsertMemory(new Models.MemoryRecord("m1", "u1", "chat", "semantic", "plain"));
        assertEquals("u1", store.getMemory("m1").userId());
    }
}
