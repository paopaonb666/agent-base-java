package io.github.paopaonb666.agentbase.memory.tools;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import io.github.paopaonb666.agentbase.core.MemoryScope;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.tools.AgentTool;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import io.github.paopaonb666.agentbase.memory.service.MemoryService;
import io.github.paopaonb666.agentbase.memory.store.InMemoryMemoryStore;
import io.github.paopaonb666.agentbase.memory.store.Models;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** WP4 条目 106：检索工具结果缓存（TTL 30s / 512 上限 / 写操作与版本失效）。 */
class MemoryToolsCacheTest {

    private final InMemoryMemoryStore store = new InMemoryMemoryStore();
    private final MemoryService memory =
            new MemoryService(store, neverEmbedder(), Settings.load(Map.of(), null), null, null);
    private final List<AgentTool> tools = MemoryTools.build(memory);

    private static io.github.paopaonb666.agentbase.memory.embeddings.EmbeddingClient neverEmbedder() {
        return new io.github.paopaonb666.agentbase.memory.embeddings.EmbeddingClient() {
            @Override public Integer dims() { return null; }
            @Override public java.util.List<java.util.List<Float>> embed(java.util.List<String> texts) {
                return null;
            }
            @Override public boolean probe() { return false; }
        };
    }

    private AgentTool tool(String name) {
        return tools.stream().filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    @AfterEach
    void clearScope() {
        MemoryScope.clear();
    }

    private static String call(AgentTool tool, String argsJson, AgentTool.ToolContext ctx)
            throws Exception {
        return tool.call(argsJson, ctx);
    }

    @Test
    void memorySearchCachesAndInvalidatesOnServiceWriteAndVersionChange() throws Exception {
        MemoryScope.set("alice", "chat:t1");
        Models.MemoryRecord record = memory.addMemory("alice", "chat", "部署环境 Ubuntu 22.04",
                "semantic", List.of(), 0.5, "");
        String first = call(tool("memory_search"), "{\"query\": \"部署环境\"}", null);
        assertTrue(first.contains("Ubuntu"), first);

        // 绕过 service 直接删 store：缓存仍命中（证明走了结果缓存）。
        store.deleteMemory(record.memoryId());
        assertEquals(first, call(tool("memory_search"), "{\"query\": \"部署环境\"}", null));

        // 服务层显式失效（版本递增）后重新检索，结果为空。
        memory.invalidateSearchCache();
        assertEquals("（没有找到相关记忆）",
                call(tool("memory_search"), "{\"query\": \"部署环境\"}", null));

        // memory_save 写操作清空本地缓存：随后检索立即可见。
        call(tool("memory_save"), "{\"content\": \"用户偏好深色主题\"}", null);
        String afterSave = call(tool("memory_search"), "{\"query\": \"深色主题\"}", null);
        assertTrue(afterSave.contains("深色主题"), afterSave);
    }

    @Test
    void knowledgeSearchCachesAndReEmitsSourcesOnHit() throws Exception {
        store.putChunks(List.of(new Models.DocChunk("c1", "f1", "t", "alice", "chat", 0,
                "部署文档：生产环境使用 MySQL", List.of(), new byte[0], null, 1.0)));
        MemoryScope.set("alice", "chat:t1");
        var emitted = new CopyOnWriteArrayList<Object>();
        var nodeContext = new io.github.paopaonb666.agentbase.core.graph.NodeContext() {
            @Override public io.github.paopaonb666.agentbase.core.graph.RunConfig config() { return null; }
            @Override public void emit(Object event) { emitted.add(event); }
            @Override public String callTool(String name, String argsJson) { return ""; }
            @Override public io.github.paopaonb666.agentbase.core.tools.ToolPool tools() { return null; }
            @Override public boolean cancelled() { return false; }
        };
        var ctx = new AgentTool.ToolContext(null, nodeContext);
        String first = call(tool("knowledge_search"), "{\"query\": \"部署文档\"}", ctx);
        assertTrue(first.contains("MySQL"), first);
        assertEquals(1, emitted.size());

        // 直接删分块（绕过 service）：缓存仍命中，且命中时补发 sources 事件。
        store.deleteChunksForFile("f1");
        String cached = call(tool("knowledge_search"), "{\"query\": \"部署文档\"}", ctx);
        assertEquals(first, cached);
        assertEquals(2, emitted.size());
        Events.SourcesEvent sources = emitted.stream()
                .filter(Events.SourcesEvent.class::isInstance)
                .map(Events.SourcesEvent.class::cast)
                .reduce((a, b) -> b).orElseThrow();
        assertEquals("文件 f1 第 1 段", sources.sources().get(0).title());

        memory.invalidateSearchCache();
        assertEquals("（知识库中没有相关内容）",
                call(tool("knowledge_search"), "{\"query\": \"部署文档\"}", ctx));
    }

    @Test
    void cacheConstantsMatchPythonContract() {
        assertEquals(30.0, MemoryTools.TOOL_SEARCH_CACHE_TTL_SECONDS);
        assertEquals(512, MemoryTools.TOOL_SEARCH_CACHE_MAX_ENTRIES);
    }
}
