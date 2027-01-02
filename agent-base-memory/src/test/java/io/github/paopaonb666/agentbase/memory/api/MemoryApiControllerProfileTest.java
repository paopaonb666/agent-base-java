package io.github.paopaonb666.agentbase.memory.api;

import java.lang.reflect.Constructor;
import java.util.List;
import java.util.Map;

import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends;
import io.github.paopaonb666.agentbase.memory.service.MemoryService;
import io.github.paopaonb666.agentbase.memory.store.InMemoryMemoryStore;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GUI 验收：GET /v1/memory/profile 在无画像时必须返回
 * {"profile": null}，而不是因 Map.of 拒绝 null 值抛 NPE 变成 500。
 */
class MemoryApiControllerProfileTest {

    private final InMemoryMemoryStore store = new InMemoryMemoryStore();
    private final MemoryService memory =
            new MemoryService(store, neverEmbedder(), Settings.load(Map.of(), null), null, null);
    private final MemoryApiController controller =
            new MemoryApiController(runtimeWith(memory), PASS_THROUGH_AUTH);

    private static final AuthBackends.AuthBackend PASS_THROUGH_AUTH =
            (userId, sig, ts, nonce, settings) ->
                    userId == null || userId.isEmpty() ? "default" : userId;

    private static io.github.paopaonb666.agentbase.memory.embeddings.EmbeddingClient neverEmbedder() {
        return new io.github.paopaonb666.agentbase.memory.embeddings.EmbeddingClient() {
            @Override public Integer dims() { return null; }
            @Override public java.util.List<java.util.List<Float>> embed(java.util.List<String> texts) {
                return null;
            }
            @Override public boolean probe() { return false; }
        };
    }

    private static AgentRuntime runtimeWith(MemoryService memory) {
        try {
            Constructor<AgentRuntime> ctor = AgentRuntime.class.getDeclaredConstructor(
                    Settings.class,
                    io.github.paopaonb666.agentbase.core.llm.ModelRuntime.class,
                    Map.class,
                    io.github.paopaonb666.agentbase.core.tools.ToolPool.class,
                    io.github.paopaonb666.agentbase.core.graph.Checkpointer.class,
                    io.github.paopaonb666.agentbase.extensions.toollog.ToolCallRecorder.class,
                    io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileStore.class,
                    AgentModule.MemoryServicePort.class,
                    io.github.paopaonb666.agentbase.core.storage.CoreStore.class,
                    AgentModule.PlanStorePort.class);
            ctor.setAccessible(true);
            return ctor.newInstance(Settings.load(Map.of(), null), null, Map.of(), null,
                    null, null, null, memory, null, null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("AgentRuntime 反射装配失败", e);
        }
    }

    @Test
    void absentProfileReturnsExplicitNullValue() {
        Map<String, Object> out = controller.profile("alice", null, null, null);
        assertTrue(out.containsKey("profile"), "无画像也必须保留 profile 键: " + out);
        assertNull(out.get("profile"));
    }

    @Test
    void storedProfileIsReturned() {
        memory.saveProfile("alice", Map.of("preferences", List.of("简洁的技术回答")));
        Map<String, Object> out = controller.profile("alice", null, null, null);
        assertEquals(Map.of("preferences", List.of("简洁的技术回答")), out.get("profile"));
    }
}
