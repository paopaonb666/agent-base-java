package io.github.paopaonb666.agentbase.entrypoints.server.routes;

import java.lang.reflect.Constructor;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;

import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.InMemoryCheckpointer;
import io.github.paopaonb666.agentbase.core.storage.CoreStore;
import io.github.paopaonb666.agentbase.core.storage.MemoryCoreStore;
import io.github.paopaonb666.agentbase.core.storage.MessageNodeRecord;
import io.github.paopaonb666.agentbase.core.storage.tree.TreeNodes;
import io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends;
import io.github.paopaonb666.agentbase.entrypoints.server.HttpError;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 树路由端点矩阵（ADR-013 Java 对等）：全端点走真实内存树 + marker 图
 * runtime（反射装配，路由测试惯例）——树读（首访迁移）、节点维护、子树
 * 软删/恢复（指针回滚）、分支切换、双格式导出、越权 404、树忙 503 形态。
 */
class TreeRoutesEndpointTest {

    private static final AuthBackends.AuthBackend PASS_THROUGH_AUTH = new AuthBackends.AuthBackend() {
        @Override
        public String authenticate(String userIdHeader, String sigHeader, String timestampHeader,
                                   String nonceHeader, Settings settings) {
            return userIdHeader == null || userIdHeader.isEmpty() ? "default" : userIdHeader;
        }
    };

    private static AgentRuntime buildRuntime(Map<String, AgentModule> modules,
                                             CoreStore threadIndex) throws Exception {
        Constructor<AgentRuntime> ctor = AgentRuntime.class.getDeclaredConstructor(
                Settings.class, io.github.paopaonb666.agentbase.core.llm.ModelRuntime.class,
                Map.class, io.github.paopaonb666.agentbase.core.tools.ToolPool.class,
                io.github.paopaonb666.agentbase.core.graph.Checkpointer.class,
                io.github.paopaonb666.agentbase.extensions.toollog.ToolCallRecorder.class,
                io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileStore.class,
                AgentModule.MemoryServicePort.class,
                io.github.paopaonb666.agentbase.core.storage.CoreStore.class,
                AgentModule.PlanStorePort.class);
        ctor.setAccessible(true);
        return ctor.newInstance(Settings.load(Map.of("ENV", "development")), null, modules,
                null, new InMemoryCheckpointer(), null, null, null, threadIndex, null);
    }

    /** 最小 chat 图：单节点空转（树迁移从 checkpointer 快照取消息）。 */
    private static AgentModule plainModule(String name) {
        return new AgentModule() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description() {
                return "plain " + name;
            }

            @Override
            public CompiledGraph buildGraph(ModuleContext ctx) {
                return io.github.paopaonb666.agentbase.core.graph.GraphBuilder.begin()
                        .addNode("agent", (state, nodeCtx) -> Map.of())
                        .entry("agent")
                        .addEdge("agent", io.github.paopaonb666.agentbase.core.graph.GraphBuilder.END)
                        .compile(ctx.checkpointer(), name);
            }

            @Override
            public List<io.github.paopaonb666.agentbase.core.tools.AgentTool> getTools() {
                return List.of();
            }
        };
    }

    /** 种子一个已有树（root human + ai 叶子 + 指针）+ 属主索引行。 */
    private record Seed(MemoryCoreStore store, String rootId, String leafId) {
    }

    private Seed seedThread(MemoryCoreStore store, String fullThreadId) {
        store.claimThreadIndex(io.github.paopaonb666.agentbase.core.storage.ThreadIndexRecord.create(
                fullThreadId, "alice", "chat", "标题"));
        MessageNodeRecord root = TreeNodes.fromChatMessage(
                UserMessage.from("第一问"), fullThreadId, null, 0);
        store.appendNode(root);
        MessageNodeRecord leaf = TreeNodes.fromChatMessage(
                AiMessage.from("第一答"), fullThreadId, root.nodeId(), 1);
        store.appendNode(leaf);
        store.setCurrentNode(fullThreadId, leaf.nodeId());
        return new Seed(store, root.nodeId(), leaf.nodeId());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> treeOf(TreeRoutes routes, String threadId, String user) {
        return (Map<String, Object>) routes.getThreadTree("chat", threadId, false,
                user, null, null, null);
    }

    @Test
    void treeReadMigratesLegacyThreadAndSerializes() throws Exception {
        MemoryCoreStore store = new MemoryCoreStore();
        store.claimThreadIndex(io.github.paopaonb666.agentbase.core.storage.ThreadIndexRecord.create(
                "chat:legacy", "alice", "chat", "标题"));
        AgentRuntime runtime = buildRuntime(Map.of("chat", plainModule("chat")), store);
        // 遗留快照写进 runtime 的 checkpointer（buildRuntime 硬编码实例——
        // 与 plainModule 的图共享同一 checkpointer）。
        runtime.checkpointer().put("chat:legacy",
                new io.github.paopaonb666.agentbase.core.graph.GraphState(
                        List.of(UserMessage.from("第一问"), AiMessage.from("第一答")), Map.of()));
        TreeRoutes routes = new TreeRoutes(runtime, PASS_THROUGH_AUTH);
        Map<String, Object> tree = treeOf(routes, "legacy", "alice");
        assertEquals(2, ((List<?>) tree.get("nodes")).size(), "迁移生成根链");
        assertNotNull(tree.get("current_node_id"));
        // 二次读幂等（迁移只做一次）。
        assertEquals(2, ((List<?>) treeOf(routes, "legacy", "alice").get("nodes")).size());
    }

    @Test
    void treeReadMasksForeignAndUnknownThreads() throws Exception {
        MemoryCoreStore store = new MemoryCoreStore();
        seedThread(store, "chat:own");
        AgentRuntime runtime = buildRuntime(Map.of("chat", plainModule("chat")), store);
        TreeRoutes routes = new TreeRoutes(runtime, PASS_THROUGH_AUTH);
        HttpError foreign = assertThrows(HttpError.class,
                () -> routes.getThreadTree("chat", "own", false, "mallory", null, null, null));
        assertEquals(404, foreign.status());
        HttpError missing = assertThrows(HttpError.class,
                () -> routes.getThreadTree("chat", "absent", false, "alice", null, null, null));
        assertEquals(404, missing.status());
        HttpError unknownModule = assertThrows(HttpError.class,
                () -> routes.getThreadTree("ghost", "own", false, "alice", null, null, null));
        assertEquals(404, unknownModule.status());
    }

    @Test
    void patchNodeRenamesAndStars() throws Exception {
        MemoryCoreStore store = new MemoryCoreStore();
        Seed seed = seedThread(store, "chat:patch");
        AgentRuntime runtime = buildRuntime(Map.of("chat", plainModule("chat")), store);
        TreeRoutes routes = new TreeRoutes(runtime, PASS_THROUGH_AUTH);
        Map<String, Object> out = routes.patchNode("chat", "patch", seed.rootId(),
                new TreeRoutes.NodePatchRequest("起点", true, null),
                "alice", null, null, null);
        @SuppressWarnings("unchecked")
        Map<String, Object> node = (Map<String, Object>) out.get("node");
        assertEquals("起点", node.get("label"));
        assertEquals(Boolean.TRUE, node.get("starred"));
        // 空标签 400；缺节点 404。
        HttpError empty = assertThrows(HttpError.class, () -> routes.patchNode("chat", "patch",
                seed.rootId(), new TreeRoutes.NodePatchRequest("", null, null),
                "alice", null, null, null));
        assertEquals(400, empty.status());
        HttpError missing = assertThrows(HttpError.class, () -> routes.patchNode("chat", "patch",
                "no-such-node", new TreeRoutes.NodePatchRequest("x", null, null),
                "alice", null, null, null));
        assertEquals(404, missing.status());
    }

    @Test
    void deleteSubtreeRequiresCascadeAndRollsBackPointer() throws Exception {
        MemoryCoreStore store = new MemoryCoreStore();
        Seed seed = seedThread(store, "chat:del");
        // 分岔：root 下第二个 human（带 ai 孩子）。
        MessageNodeRecord branch = TreeNodes.fromChatMessage(
                UserMessage.from("分岔问"), "chat:del", seed.rootId(), 2);
        store.appendNode(branch);
        MessageNodeRecord branchAi = TreeNodes.fromChatMessage(
                AiMessage.from("分支答"), "chat:del", branch.nodeId(), 3);
        store.appendNode(branchAi);
        store.setCurrentNode("chat:del", branchAi.nodeId()); // 指针在被删子树内
        AgentRuntime runtime = buildRuntime(Map.of("chat", plainModule("chat")), store);
        TreeRoutes routes = new TreeRoutes(runtime, PASS_THROUGH_AUTH);
        // 非叶子不带 cascade → 409。
        HttpError needCascade = assertThrows(HttpError.class, () -> routes.deleteSubtree(
                "chat", "del", branch.nodeId(), false, "alice", null, null, null));
        assertEquals(409, needCascade.status());
        // cascade → 整棵子树软删 + 指针回滚到最近存活祖先（root）。
        Map<String, Object> out = routes.deleteSubtree("chat", "del", branch.nodeId(), true,
                "alice", null, null, null);
        assertEquals(2, out.get("deleted"));
        assertEquals(Boolean.TRUE, out.get("pointer_rolled_back"));
        assertEquals(seed.rootId(), store.getCurrentNode("chat:del"));
        // 根不可删 400；缺节点 404。
        HttpError rootDelete = assertThrows(HttpError.class, () -> routes.deleteSubtree(
                "chat", "del", seed.rootId(), true, "alice", null, null, null));
        assertEquals(400, rootDelete.status());
        HttpError missing = assertThrows(HttpError.class, () -> routes.deleteSubtree(
                "chat", "del", "nope", false, "alice", null, null, null));
        assertEquals(404, missing.status());
    }

    @Test
    void restoreSubtreeBringsNodesBack() throws Exception {
        MemoryCoreStore store = new MemoryCoreStore();
        Seed seed = seedThread(store, "chat:restore");
        MessageNodeRecord branch = TreeNodes.fromChatMessage(
                UserMessage.from("分岔问"), "chat:restore", seed.rootId(), 2);
        store.appendNode(branch);
        store.setNodesDeleted("chat:restore", List.of(branch.nodeId()), true);
        AgentRuntime runtime = buildRuntime(Map.of("chat", plainModule("chat")), store);
        TreeRoutes routes = new TreeRoutes(runtime, PASS_THROUGH_AUTH);
        Map<String, Object> out = routes.restoreSubtree("chat", "restore", branch.nodeId(),
                "alice", null, null, null);
        assertEquals(1, out.get("restored"));
        long alive = 0;
        for (Object n : (List<?>) treeOf(routes, "restore", "alice").get("nodes")) {
            if (!Boolean.TRUE.equals(((Map<?, ?>) n).get("deleted"))) {
                alive++;
            }
        }
        assertEquals(3, alive, "恢复后存活节点数回升（root+leaf+branch）");
    }

    @Test
    void jumpSwitchesPointerAndRejectsMissingNodes() throws Exception {
        MemoryCoreStore store = new MemoryCoreStore();
        Seed seed = seedThread(store, "chat:jump");
        AgentRuntime runtime = buildRuntime(Map.of("chat", plainModule("chat")), store);
        TreeRoutes routes = new TreeRoutes(runtime, PASS_THROUGH_AUTH);
        Map<String, Object> out = routes.jumpBranch("chat", "jump",
                new TreeRoutes.JumpRequest(seed.rootId()), "alice", null, null, null);
        assertEquals(seed.rootId(), out.get("current_node_id"));
        assertEquals(seed.rootId(), store.getCurrentNode("chat:jump"));
        HttpError missing = assertThrows(HttpError.class, () -> routes.jumpBranch("chat", "jump",
                new TreeRoutes.JumpRequest("nope"), "alice", null, null, null));
        assertEquals(404, missing.status());
    }

    @Test
    void exportRendersMarkdownAndJsonShapes() throws Exception {
        MemoryCoreStore store = new MemoryCoreStore();
        Seed seed = seedThread(store, "chat:export");
        AgentRuntime runtime = buildRuntime(Map.of("chat", plainModule("chat")), store);
        TreeRoutes routes = new TreeRoutes(runtime, PASS_THROUGH_AUTH);
        Map<String, Object> md = routes.exportTree("chat", "export", "md",
                "alice", null, null, null);
        assertEquals("md", md.get("format"));
        String content = String.valueOf(md.get("content"));
        assertTrue(content.contains("# 标题"), content);
        assertTrue(content.contains("## 主线"), content);
        Map<String, Object> json = routes.exportTree("chat", "export", "json",
                "alice", null, null, null);
        assertEquals(2, ((List<?>) json.get("nodes")).size());
        assertNotNull(json.get("title"));
    }

    @Test
    void storeUnavailableGives503() throws Exception {
        // threadIndex null（存储降级形态）→ 树端点 503。
        AgentRuntime runtime = buildRuntime(Map.of("chat", plainModule("chat")), null);
        TreeRoutes routes = new TreeRoutes(runtime, PASS_THROUGH_AUTH);
        HttpError error = assertThrows(HttpError.class,
                () -> routes.getThreadTree("chat", "x", false, "alice", null, null, null));
        assertEquals(503, error.status());
    }

    @Test
    void restoreSubtreeRestoresDeletedAncestorsAndRejectsMissing() throws Exception {
        // T2：父链上仍处于删除态的祖先一并恢复，避免"父已删、子存活"半活树。
        MemoryCoreStore store = new MemoryCoreStore();
        Seed seed = seedThread(store, "chat:restore2");
        MessageNodeRecord branch = TreeNodes.fromChatMessage(
                UserMessage.from("分岔问"), "chat:restore2", seed.rootId(), 2);
        store.appendNode(branch);
        MessageNodeRecord grandchild = TreeNodes.fromChatMessage(
                AiMessage.from("分岔答"), "chat:restore2", branch.nodeId(), 3);
        store.appendNode(grandchild);
        store.setNodesDeleted("chat:restore2",
                List.of(branch.nodeId(), grandchild.nodeId()), true);
        AgentRuntime runtime = buildRuntime(Map.of("chat", plainModule("chat")), store);
        TreeRoutes routes = new TreeRoutes(runtime, PASS_THROUGH_AUTH);

        Map<String, Object> out = routes.restoreSubtree("chat", "restore2",
                grandchild.nodeId(), "alice", null, null, null);
        assertEquals(2, out.get("restored"), "子节点与删除态祖先一并恢复");
        long alive = 0;
        for (Object n : (List<?>) treeOf(routes, "restore2", "alice").get("nodes")) {
            if (!Boolean.TRUE.equals(((Map<?, ?>) n).get("deleted"))) {
                alive++;
            }
        }
        assertEquals(4, alive, "恢复后 root+leaf+branch+grandchild 全部存活");

        HttpError missing = assertThrows(HttpError.class, () -> routes.restoreSubtree(
                "chat", "restore2", "nope", "alice", null, null, null));
        assertEquals(404, missing.status());
    }
}
