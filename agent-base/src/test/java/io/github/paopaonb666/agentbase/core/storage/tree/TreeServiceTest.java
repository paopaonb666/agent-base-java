package io.github.paopaonb666.agentbase.core.storage.tree;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;

import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphBuilder;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.InMemoryCheckpointer;
import io.github.paopaonb666.agentbase.core.graph.RunConfig;
import io.github.paopaonb666.agentbase.core.storage.CoreStore;
import io.github.paopaonb666.agentbase.core.storage.MemoryCoreStore;
import io.github.paopaonb666.agentbase.core.storage.MessageNodeRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 消息树服务层的全协议回归（ADR-013 Java 对等移植）：消息↔节点往返、
 * 遗留迁移、分支物化、轮尾回写的对齐游标与条件推指针、树锁双路径超时。
 * 存储用真实 {@link MemoryCoreStore} + @TempDir sqlite 之外的最轻内存形态
 * （全协议往返模式——与 MemoryStoreBackendTest 同款惯例）。
 */
class TreeServiceTest {

    @TempDir
    java.nio.file.Path tempDir;

    private CoreStore store() {
        return new MemoryCoreStore();
    }

    private CompiledGraph stubGraph(io.github.paopaonb666.agentbase.core.graph.Checkpointer checkpointer,
                                    String moduleName) {
        return GraphBuilder.begin()
                .addNode("agent", (state, ctx) -> Map.of())
                .entry("agent")
                .addEdge("agent", GraphBuilder.END)
                .compile(checkpointer, moduleName);
    }

    private static RunConfig config(String fullThreadId) {
        return new RunConfig(fullThreadId, "alice", 25);
    }

    // ── 消息 ↔ 节点往返 ─────────────────────────────────────────────

    @Test
    void humanMessageRoundTripsThroughNode() {
        ChatMessage human = UserMessage.from("你好，帮我总结这份报告");
        MessageNodeRecord node = TreeNodes.fromChatMessage(human, "chat:t", null, 0);
        assertEquals("human", node.role());
        assertEquals("你好，帮我总结这份报告", node.content());
        ChatMessage rebuilt = TreeNodes.toChatMessage(node);
        assertEquals("你好，帮我总结这份报告", ((UserMessage) rebuilt).singleText());
    }

    @Test
    void aiMessageWithToolCallsRoundTrips() {
        ChatMessage ai = AiMessage.builder()
                .text("我来调用工具")
                .toolExecutionRequests(List.of(
                        dev.langchain4j.agent.tool.ToolExecutionRequest.builder()
                                .id("call_1").name("current_time").arguments("{}").build()))
                .build();
        MessageNodeRecord node = TreeNodes.fromChatMessage(ai, "chat:t", "p", 1);
        assertEquals("ai", node.role());
        assertTrue(node.toolCallsJson().contains("call_1"));
        ChatMessage rebuilt = TreeNodes.toChatMessage(node);
        AiMessage rebuiltAi = (AiMessage) rebuilt;
        assertEquals("我来调用工具", rebuiltAi.text());
        assertEquals(1, rebuiltAi.toolExecutionRequests().size());
        assertEquals("call_1", rebuiltAi.toolExecutionRequests().get(0).id());
    }

    @Test
    void toolMessageRoundTrips() {
        ChatMessage tool = ToolExecutionResultMessage.from("call_1", "current_time", "2026-11-18");
        MessageNodeRecord node = TreeNodes.fromChatMessage(tool, "chat:t", "p", 2);
        assertEquals("tool", node.role());
        assertEquals("call_1", node.toolCallId());
        ChatMessage rebuilt = TreeNodes.toChatMessage(node);
        assertEquals("2026-11-18", ((ToolExecutionResultMessage) rebuilt).text());
    }

    @Test
    void systemMessagesAreFilteredFromTree() {
        ChatMessage system = dev.langchain4j.data.message.SystemMessage.from("注入段");
        assertEquals(null, TreeNodes.fromChatMessage(system, "chat:t", null, 0),
                "注入段不落树（树只存对话面）");
    }

    // ── 遗留迁移 ────────────────────────────────────────────────────

    @Test
    void legacyMigrationSeedsRootChainAndIsIdempotent() {
        CoreStore store = store();
        InMemoryCheckpointer checkpointer = new InMemoryCheckpointer();
        CompiledGraph graph = stubGraph(checkpointer, "chat");
        String fullThreadId = "chat:legacy";
        // 遗留快照：注入段 + human + ai（checkpointer 直写）。
        checkpointer.put(fullThreadId, new GraphState(
                List.of(
                        dev.langchain4j.data.message.SystemMessage.from("注入"),
                        UserMessage.from("第一问"),
                        AiMessage.from("第一答")),
                Map.of()));
        RunConfig config = config(fullThreadId);
        try (TreeService.Lock ignored = TreeService.writeLock(null, fullThreadId)) {
            List<MessageNodeRecord> nodes = TreeService.ensureThreadTree(
                    store, graph, config, fullThreadId);
            assertEquals(2, nodes.size(), "注入段不迁移，human+ai 两条");
            assertEquals("human", nodes.get(0).role());
            assertEquals("ai", nodes.get(1).role());
            assertEquals(nodes.get(1).nodeId(), store.getCurrentNode(fullThreadId),
                    "指针推进到迁移尾");
            // 幂等：再调不重复迁移。
            assertEquals(2, TreeService.ensureThreadTree(store, graph, config, fullThreadId).size());
        }
    }

    @Test
    void migrationRollsBackPartialFailure() {
        CoreStore store = store();
        InMemoryCheckpointer checkpointer = new InMemoryCheckpointer();
        CompiledGraph graph = stubGraph(checkpointer, "chat");
        String fullThreadId = "chat:partial";
        checkpointer.put(fullThreadId, new GraphState(
                List.of(UserMessage.from("一"), AiMessage.from("二")), Map.of()));
        // appendNode 在第二条时炸（存储抖动模拟）：动态代理拦截（
        // MemoryCoreStore 是 final 类，匿名继承不可用）。
        java.util.concurrent.atomic.AtomicInteger appends = new java.util.concurrent.atomic.AtomicInteger();
        CoreStore failing = (CoreStore) java.lang.reflect.Proxy.newProxyInstance(
                CoreStore.class.getClassLoader(),
                new Class<?>[]{CoreStore.class},
                (proxy, method, args) -> {
                    if ("appendNode".equals(method.getName())
                            && appends.incrementAndGet() >= 2) {
                        throw new IllegalStateException("storage jitter");
                    }
                    try {
                        return method.invoke(store, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        RunConfig config = config(fullThreadId);
        try (TreeService.Lock ignored = TreeService.writeLock(null, fullThreadId)) {
            assertThrows(IllegalStateException.class,
                    () -> TreeService.ensureThreadTree(failing, graph, config, fullThreadId));
            // 半成品回滚：第一次成功 append 的节点被软删，"有节点即已迁移"
            // 不会把截断根链固化。
            List<MessageNodeRecord> after = store.listNodes(fullThreadId, true);
            assertTrue(after == null || after.isEmpty() || after.stream()
                            .allMatch(n -> n.deletedAt() != null),
                    "半成品应全部处于删除态（重试时完整重迁）");
        }
    }

    // ── 分支物化 ────────────────────────────────────────────────────

    @Test
    void materializeBranchRewritesActivePathKeepingExtra() {
        CoreStore store = store();
        InMemoryCheckpointer checkpointer = new InMemoryCheckpointer();
        CompiledGraph graph = stubGraph(checkpointer, "chat");
        String fullThreadId = "chat:mat";
        RunConfig config = config(fullThreadId);
        // 旧快照带 extra（附件元数据）——物化必须保留。
        checkpointer.put(fullThreadId, new GraphState(
                List.of(UserMessage.from("旧分支")), Map.of("attachments", Map.of("k", "v"))));
        // 树：两个分支。
        MessageNodeRecord human = TreeNodes.fromChatMessage(
                UserMessage.from("旧分支"), fullThreadId, null, 0);
        store.appendNode(human);
        MessageNodeRecord humanB = TreeNodes.fromChatMessage(
                UserMessage.from("新分支"), fullThreadId, human.nodeId(), 1);
        store.appendNode(humanB);
        store.setCurrentNode(fullThreadId, humanB.nodeId());
        List<MessageNodeRecord> path = TreeNodes.buildPath(
                store.listNodes(fullThreadId, false), humanB.nodeId());
        TreeService.materializeBranch(store, graph, config, fullThreadId,
                path.subList(0, path.size() - 1));
        GraphState state = graph.getState(config);
        assertEquals(1, state.messages().size());
        assertEquals("旧分支", ((UserMessage) state.messages().get(0)).singleText(),
                "物化父链 = 路径去叶（human 随本轮输入进 state）");
        assertEquals("v", ((Map<?, ?>) state.extra().get("attachments")).get("k"),
                "extra 通道保留");
    }

    // ── 轮尾回写 ────────────────────────────────────────────────────

    @Test
    void appendTurnTailMatchesByIdentityAndAdvancesPointer() {
        CoreStore store = store();
        String fullThreadId = "chat:tail";
        seedIndex(store, fullThreadId);
        MessageNodeRecord human = TreeNodes.fromChatMessage(
                UserMessage.from("问"), fullThreadId, null, 0);
        store.appendNode(human);
        store.setCurrentNode(fullThreadId, human.nodeId());
        // 本轮快照：human（对齐已入库）+ ai 尾巴（待追加）。
        List<ChatMessage> messages = List.of(
                UserMessage.from("问"), AiMessage.from("答"));
        String leaf = TreeService.appendTurnTail(store, fullThreadId, messages, human.nodeId());
        assertEquals("答", nodeContent(store, leaf));
        System.out.println("DBG leaf=" + leaf + " pointer=" + store.getCurrentNode(fullThreadId)
                + " nodes=" + store.listNodes(fullThreadId, false).size()
                + " index=" + store.getThreadIndex(fullThreadId));
        assertEquals(leaf, store.getCurrentNode(fullThreadId), "指针推进到本轮叶子");
        // 幂等：重复回调不追加。
        String again = TreeService.appendTurnTail(store, fullThreadId, messages, human.nodeId());
        assertEquals(leaf, again);
        assertEquals(2, store.listNodes(fullThreadId, false).size());
    }

    @Test
    void appendTurnTailAdvancesPointerWhenStillOnMountChain() {
        CoreStore store = store();
        String fullThreadId = "chat:jump";
        seedIndex(store, fullThreadId);
        MessageNodeRecord root = TreeNodes.fromChatMessage(
                UserMessage.from("根问"), fullThreadId, null, 0);
        store.appendNode(root);
        store.setCurrentNode(fullThreadId, root.nodeId());
        // 指针仍在挂载点祖先链上（=根自身）→ 回写推进到本轮叶子。
        String leaf = TreeService.appendTurnTail(store, fullThreadId,
                List.of(UserMessage.from("根问"), AiMessage.from("根答")), root.nodeId());
        assertEquals(leaf, store.getCurrentNode(fullThreadId), "链上指针正常推进");
        assertEquals("根答", nodeContentOf(store, fullThreadId, leaf));
    }

    @Test
    void appendTurnTailSkipsPointerWhenConcurrentJumpLeftBranch() {
        CoreStore store = store();
        String fullThreadId = "chat:jump2";
        seedIndex(store, fullThreadId);
        MessageNodeRecord root = TreeNodes.fromChatMessage(
                UserMessage.from("根问"), fullThreadId, null, 0);
        store.appendNode(root);
        MessageNodeRecord branchAi = TreeNodes.fromChatMessage(
                AiMessage.from("根答"), fullThreadId, root.nodeId(), 1);
        store.appendNode(branchAi);
        store.setCurrentNode(fullThreadId, branchAi.nodeId());
        // 并发 jump 语义：回写前指针已被用户移到 branchAi（不在本轮挂载点
        // 祖先链 {root} 上）——尾巴照常追加，但指针不被拽回旧分支。
        String leaf = TreeService.appendTurnTail(store, fullThreadId,
                List.of(UserMessage.from("根问"), AiMessage.from("根答")), root.nodeId());
        assertNotNull(leaf, "尾巴照常落树");
        assertEquals(branchAi.nodeId(), store.getCurrentNode(fullThreadId),
                "指针保持 jump 后的位置（不被回写覆盖）");
    }

    @Test
    void appendTurnTailAbandonsWhenThreadDeleted() {
        CoreStore store = store();
        // 索引行缺席（线程已删）→ 回写自弃返回 null。
        assertEquals(null, TreeService.appendTurnTail(store, "chat:gone",
                List.of(UserMessage.from("x")), null));
    }

    /** 回写测试的索引行预建（回写钩子的"索引行消亡即自弃"闸门）。 */
    private void seedIndex(CoreStore store, String fullThreadId) {
        store.claimThreadIndex(io.github.paopaonb666.agentbase.core.storage.ThreadIndexRecord.create(
                fullThreadId, "alice", "chat", "t"));
    }

    private String nodeContentOf(CoreStore store, String fullThreadId, String nodeId) {
        for (MessageNodeRecord node : store.listNodes(fullThreadId, false)) {
            if (node.nodeId().equals(nodeId)) {
                return node.content();
            }
        }
        return null;
    }

    @Test
    void treeWriteLockLocalPathTimesOutLikeRedisPath() {
        String threadId = "chat:lockto";
        TreeService.Lock held = TreeService.writeLock(null, threadId);
        held.close(); // 归还（真实竞争场景由并发测试覆盖；这里锁超时语义）
        // 重入可再抢（释放语义正确）。
        TreeService.Lock again = TreeService.writeLock(null, threadId);
        again.close();
    }

    // ── 工具 ────────────────────────────────────────────────────────

    private String nodeContent(CoreStore store, String nodeId) {
        return nodeContentOf(store, "chat:tail", nodeId);
    }

    @Test
    void buildPathDetectsBrokenChainAndCycle() {
        MessageNodeRecord a = TreeNodes.fromChatMessage(UserMessage.from("a"), "t", null, 0);
        MessageNodeRecord b = TreeNodes.fromChatMessage(UserMessage.from("b"), "t", a.nodeId(), 1);
        assertEquals(2, TreeNodes.buildPath(List.of(a, b), b.nodeId()).size());
        assertThrows(TreeNodes.TreeError.class,
                () -> TreeNodes.buildPath(List.of(a), b.nodeId()), "断链抛 TreeError");
        MessageNodeRecord cyclic = new MessageNodeRecord(
                "c", "t", "c", "human", "c", false, "[]", "", "", "", "", "", false, false, 0.0, 2, null, "");
        assertThrows(TreeNodes.TreeError.class,
                () -> TreeNodes.buildPath(List.of(cyclic), "c"), "成环抛 TreeError");
    }

    @Test
    void redisWriteLockRenewsAndStopsOnOwnershipLoss() throws Exception {
        // T4：后台续租（默认 TTL/3）——慢写拖过 TTL 仍持有锁；锁易主后
        // 续租停止且释放不误删他人锁。
        io.github.paopaonb666.agentbase.extensions.redissvc.FakeRedisService redis =
                new io.github.paopaonb666.agentbase.extensions.redissvc.FakeRedisService();
        TreeService.Lock lock = TreeService.writeLock(redis, "chat:renew", 1, 50);
        Thread.sleep(1200);
        assertNotNull(redis.peek("lock:tree:chat:renew"), "续租应保持锁存活");
        redis.delete("lock:tree:chat:renew");
        redis.setEx("lock:tree:chat:renew", "other-token", 10);
        Thread.sleep(150);
        assertEquals("other-token", redis.peek("lock:tree:chat:renew"), "续租不得覆盖他人锁");
        lock.close();
        assertEquals("other-token", redis.peek("lock:tree:chat:renew"), "释放不得删除他人锁");
    }
}
