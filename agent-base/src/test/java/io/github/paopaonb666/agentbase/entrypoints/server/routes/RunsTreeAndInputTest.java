package io.github.paopaonb666.agentbase.entrypoints.server.routes;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.context.ContextEngine;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphBuilder;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.InMemoryCheckpointer;
import io.github.paopaonb666.agentbase.core.run.MemoryRunStore;
import io.github.paopaonb666.agentbase.core.run.RunInput;
import io.github.paopaonb666.agentbase.core.run.RunRecord;
import io.github.paopaonb666.agentbase.core.run.RunStatus;
import io.github.paopaonb666.agentbase.core.storage.MemoryCoreStore;
import io.github.paopaonb666.agentbase.core.storage.MessageNodeRecord;
import io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends;
import io.github.paopaonb666.agentbase.entrypoints.server.HttpError;
import io.github.paopaonb666.agentbase.entrypoints.server.RunInlineDispatcher;
import io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileInfo;
import io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileStores;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** /v1/runs 的树准备（确定性节点 id/幂等/regenerate）与执行期输入物化（附件/分支）。 */
class RunsTreeAndInputTest {

    private static final AuthBackends.AuthBackend AUTH = (userId, sig, ts, nonce, settings) ->
            userId == null || userId.isEmpty() ? "default" : userId;

    private Settings settings;
    private MemoryRunStore runStore;
    private MemoryCoreStore coreStore;
    private InMemoryCheckpointer checkpointer;
    private UploadedFileStores.MemoryUploadedFileStore fileStore;
    private CompiledGraph graph;
    private AtomicReference<GraphState> seen;
    private AgentRuntime runtime;
    private RunsRoutes routes;

    @BeforeEach
    void setUp() {
        settings = Settings.load(Map.of("ENV", "development"), null);
        settings.run.maxActivePerUser = 100;
        runStore = new MemoryRunStore();
        coreStore = new MemoryCoreStore();
        checkpointer = new InMemoryCheckpointer();
        fileStore = new UploadedFileStores.MemoryUploadedFileStore();
        seen = new AtomicReference<>();
        graph = GraphBuilder.begin()
                .addNode("chat", (state, ctx) -> {
                    seen.set(state);
                    ctx.emitDelta("回复");
                    return Map.of(GraphState.MESSAGES, List.of(AiMessage.from("回复")));
                })
                .entry("chat")
                .addEdge("chat", GraphBuilder.END)
                .compile(checkpointer, "chat");
        runtime = mock(AgentRuntime.class);
        when(runtime.settings()).thenReturn(settings);
        when(runtime.runStore()).thenReturn(runStore);
        when(runtime.threadIndex()).thenReturn(coreStore);
        when(runtime.graph("chat")).thenReturn(graph);
        when(runtime.fileStore()).thenReturn(fileStore);
        when(runtime.modules()).thenReturn(Map.of("chat", mock(AgentModule.class)));
        routes = new RunsRoutes(runtime, AUTH);
    }

    private static RunsRoutes.CreateRunRequest body(String module, String threadId, String message,
                                                    List<String> attachments, String parentNodeId,
                                                    Boolean regenerate) {
        return new RunsRoutes.CreateRunRequest(module, threadId, message, attachments, null, null,
                parentNodeId, regenerate, null);
    }

    @Test
    void createRunPreparesTreeWithDeterministicHumanNodeAndExecutionWritesTail() {
        fileStore.save(new UploadedFileInfo("f1", "", "chat", "u1", "a.txt", "txt",
                null, null, false, 5, "", "hello", "hello".getBytes(StandardCharsets.UTF_8)));
        ResponseEntity<Map<String, Object>> res = routes.createRun(
                body("chat", "t-tree", "请总结附件", List.of("f1", "f1"), null, null),
                "u1", null, null, null);
        assertEquals(202, res.getStatusCode().value());
        String runId = (String) res.getBody().get("run_id");
        List<MessageNodeRecord> nodes = coreStore.listNodes("chat:t-tree", false);
        assertEquals(1, nodes.size());
        MessageNodeRecord human = nodes.get(0);
        assertEquals(runId.replace("-", ""), human.nodeId());
        assertEquals("human", human.role());
        assertEquals("请总结附件", human.content());
        assertTrue(human.attachmentsJson().contains("f1"));
        assertEquals(human.nodeId(), coreStore.getCurrentNode("chat:t-tree"));
        assertEquals(human.nodeId(), runStore.findRun(runId).orElseThrow().turnNodeId());

        try (RunInlineDispatcher dispatcher = new RunInlineDispatcher(settings, runtime, runStore)) {
            dispatcher.execute(runId);
        }
        RunRecord done = runStore.findRun(runId).orElseThrow();
        assertEquals(RunStatus.SUCCEEDED, done.status());
        GraphState state = checkpointer.get("chat:t-tree");
        assertNotNull(state);
        assertTrue(state.messages().stream().anyMatch(m -> m instanceof SystemMessage s
                && s.text().startsWith(ContextEngine.ATTACHMENT_CONTEXT_PREFIX)));
        assertTrue(state.messages().stream().anyMatch(m -> m instanceof UserMessage u
                && u.singleText().equals("请总结附件")));
        assertTrue(seen.get().messages().stream().anyMatch(m -> m instanceof UserMessage u
                && u.singleText().equals("请总结附件")));
        List<MessageNodeRecord> after = coreStore.listNodes("chat:t-tree", false);
        assertEquals(2, after.size(), "Finalizer 回写 AI 尾巴");
        MessageNodeRecord ai = after.get(1);
        assertEquals("ai", ai.role());
        assertEquals("回复", ai.content());
        assertEquals(human.nodeId(), ai.parentId());
        assertEquals(ai.nodeId(), coreStore.getCurrentNode("chat:t-tree"));
    }

    @Test
    void regenerateReusesHumanAnchorAndInputMaterializerRestoresAnchor() {
        ResponseEntity<Map<String, Object>> first = routes.createRun(
                body("chat", "t-regen", "原始问题", null, null, null),
                "u1", null, null, null);
        String runId = (String) first.getBody().get("run_id");
        try (RunInlineDispatcher dispatcher = new RunInlineDispatcher(settings, runtime, runStore)) {
            dispatcher.execute(runId);
        }
        String humanId = runStore.findRun(runId).orElseThrow().turnNodeId();
        assertEquals(2, coreStore.listNodes("chat:t-regen", false).size());

        ResponseEntity<Map<String, Object>> second = routes.createRun(
                body("chat", "t-regen", "", null, humanId, true),
                "u1", null, null, null);
        assertEquals(202, second.getStatusCode().value());
        String regenRunId = (String) second.getBody().get("run_id");
        assertEquals(2, coreStore.listNodes("chat:t-regen", false).size(),
                "regenerate 不追加新 human 节点");
        assertEquals(humanId, coreStore.getCurrentNode("chat:t-regen"));
        RunRecord regenRun = runStore.findRun(regenRunId).orElseThrow();
        assertEquals(humanId, regenRun.turnNodeId());
        RunInput input = runStore.findRunInput(regenRunId).orElseThrow();
        assertTrue(input.regenerate());
        assertEquals("", input.message());

        GraphState materialized = RunInputs.build(runtime, regenRun, input);
        assertEquals(1, materialized.messages().size());
        assertTrue(materialized.messages().get(0) instanceof UserMessage u
                && u.singleText().equals("原始问题"));
        GraphState afterMaterialize = checkpointer.get("chat:t-regen");
        assertEquals(0, afterMaterialize.messages().size(), "锚点祖先链不含锚点自身");

        GraphState minimal = new RunInput("r-min", "ignored", List.of("f1"), "parent-1", true)
                .toGraphState();
        assertTrue(minimal.messages().isEmpty());
        assertEquals(true, minimal.extra().get("regenerate"));
        assertEquals("parent-1", minimal.extra().get("parent_node_id"));
        assertEquals(List.of("f1"), minimal.extra().get("attachment_ids"));
        GraphState normal = new RunInput("r-min2", "你好", List.of("f1"), "parent-1", false)
                .toGraphState();
        assertEquals(1, normal.messages().size());
        assertEquals(List.of("f1"), normal.extra().get("attachment_ids"));
    }

    @Test
    void treePrepareIsIdempotentForSameRunId() {
        RunTreeTurns.Prepared first = RunTreeTurns.prepare(runtime, "chat", "chat",
                "chat:t-idem-tree", "t-idem-tree", "u1", "fixed-run-1", "幂等消息", null, false,
                List.of());
        RunTreeTurns.Prepared second = RunTreeTurns.prepare(runtime, "chat", "chat",
                "chat:t-idem-tree", "t-idem-tree", "u1", "fixed-run-1", "幂等消息", null, false,
                List.of());
        assertEquals(first.turnNodeId(), second.turnNodeId());
        assertEquals("fixedrun1", first.turnNodeId());
        assertTrue(first.turnNodeId().length() <= 32, "node_id 必须适配 VARCHAR(32)");
        assertEquals(1, coreStore.listNodes("chat:t-idem-tree", false).size(),
                "同 run_id 重试复用同一 human 节点");
    }
    @Test
    void createConflictRollsBackPreparedTreePointerAndNode() {
        ResponseEntity<Map<String, Object>> first = routes.createRun(
                body("chat", "t-busy", "第一轮", null, null, null),
                "u1", null, null, null);
        assertEquals(202, first.getStatusCode().value());
        String firstRunId = (String) first.getBody().get("run_id");
        String firstNode = coreStore.listNodes("chat:t-busy", false).get(0).nodeId();
        assertEquals(firstNode, coreStore.getCurrentNode("chat:t-busy"));

        HttpError conflict = org.junit.jupiter.api.Assertions.assertThrows(HttpError.class,
                () -> routes.createRun(body("chat", "t-busy", "并发第二轮", null, null, null),
                        "u1", null, null, null));
        assertEquals(409, conflict.status());
        assertEquals(1, coreStore.listNodes("chat:t-busy", false).size(),
                "create tx 失败回滚新建 human 节点");
        assertEquals(firstNode, coreStore.getCurrentNode("chat:t-busy"),
                "create tx 失败恢复原指针");
        assertEquals(1, runStore.listRunsByThread("chat:t-busy").size());
        assertNotNull(runStore.findRun(firstRunId).orElse(null));
    }

    @Test
    void imageAttachmentProducesMultimodalTreeHumanNode() {
        fileStore.save(new UploadedFileInfo("img1", "", "chat", "u1", "a.png", "png",
                null, null, false, 0, "", "", new byte[]{(byte) 0x89, 'P', 'N', 'G'}));
        ResponseEntity<Map<String, Object>> res = routes.createRun(
                body("chat", "t-img", "看图", List.of("img1"), null, null),
                "u1", null, null, null);
        assertEquals(202, res.getStatusCode().value());
        MessageNodeRecord human = coreStore.listNodes("chat:t-img", false).get(0);
        assertTrue(human.contentJson(), "多模态 human 节点 content 为 JSON 段");
        assertTrue(human.content().contains("image_url"));
        assertTrue(human.attachmentsJson().contains("img1"));
    }

}
