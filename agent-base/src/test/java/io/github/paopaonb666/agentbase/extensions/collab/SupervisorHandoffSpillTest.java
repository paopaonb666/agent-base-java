package io.github.paopaonb666.agentbase.extensions.collab;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.agent.tool.ToolSpecification;
import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.context.ContextEngine;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.InMemoryCheckpointer;
import io.github.paopaonb666.agentbase.core.graph.RunConfig;
import io.github.paopaonb666.agentbase.core.llm.ModelRuntime;
import io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileInfo;
import io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileStore;
import io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileStores;
import io.github.paopaonb666.agentbase.modules.chat.ChatModule;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * handoff 子代理结果的工具结果装饰（审查 F-14）：子代理回答与普通工具结果
 * 同规——超 TOOL_RESULT_SPILL_THRESHOLD 时外置成摘要块（file_id 引用），
 * TOOL_RESULTS 域观测告警在位。wrapUntrusted 有意不加（transfer_to_* 不在
 * 外部数据集合——登记取舍）。
 */
class SupervisorHandoffSpillTest {

    /** 脚本化替身（与 SupervisorHandoffBudgetTest 同构，局部自包含）。 */
    private static final class ScriptedModel implements ModelRuntime {
        private final Deque<AiMessage> script = new ArrayDeque<>();

        ScriptedModel(AiMessage... responses) {
            for (AiMessage response : responses) {
                script.add(response);
            }
        }

        private AiMessage next() {
            AiMessage next = script.poll();
            if (next == null) {
                throw new IllegalStateException("scripted responses exhausted");
            }
            return next;
        }

        @Override
        public ChatModel chat() {
            return new ChatModel() {
                @Override
                public ChatResponse doChat(ChatRequest request) {
                    return ChatResponse.builder().aiMessage(next()).build();
                }
            };
        }

        @Override
        public StreamingChatModel streaming() {
            return null;
        }

        @Override
        public AiMessage stream(List<ChatMessage> messages, List<ToolSpecification> tools,
                                Consumer<String> onDelta) {
            return next();
        }

        @Override
        public AiMessage invoke(List<ChatMessage> messages) {
            return next();
        }
    }

    private static AiMessage handoff(String target, String callId) {
        return new AiMessage("", List.of(dev.langchain4j.agent.tool.ToolExecutionRequest.builder()
                .id(callId)
                .name(SupervisorGraphs.HANDOFF_TOOL_PREFIX + target)
                .arguments("{}")
                .build()));
    }

    /** 九参形态注入 fileStore（外置通道）与小阈值。 */
    private static AgentModule.ModuleContext ctx(ModelRuntime model, UploadedFileStore fileStore) {
        Settings settings = Settings.load(Map.of("TOOL_RESULT_SPILL_THRESHOLD", "50"), null);
        return new AgentModule.ModuleContext(settings, model, new InMemoryCheckpointer(),
                List.of(), null, null, null, null, fileStore);
    }

    @Test
    void subagentAnswerBeyondThresholdIsExternalized() {
        String big = "长".repeat(300);
        ScriptedModel model = new ScriptedModel(
                handoff("chat", "h1"),
                AiMessage.from(big),
                AiMessage.from("final: 收尾"));
        UploadedFileStores.MemoryUploadedFileStore store = new UploadedFileStores.MemoryUploadedFileStore();
        CompiledGraph graph = SupervisorGraphs.buildSupervisorGraph(
                ctx(model, store), Map.of("chat", new ChatModule()));
        GraphState result = graph.stream(
                new GraphState(List.of(UserMessage.from("做点事")), Map.of()),
                new RunConfig("sup:spill1", "u1", 25),
                event -> {
                });

        // ToolMessage 是外置摘要块（file_id 引用 + 分页指引），不再是 300 字原文。
        ToolExecutionResultMessage tool = result.messages().stream()
                .filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> (ToolExecutionResultMessage) m)
                .findFirst()
                .orElseThrow();
        assertTrue(tool.text().startsWith(ContextEngine.SPILL_SUMMARY_PREFIX),
                "子代理回答超阈值必须外置：" + tool.text().substring(0, 60));
        assertTrue(tool.text().contains("file_id="));
        assertTrue(tool.text().contains("read_tool_result"));

        // 外置行存原文（不带摘要前缀）：存储里有全文，module 是 tool_result 哨兵。
        List<UploadedFileInfo> rows = store.listForUser("u1");
        assertEquals(1, rows.size(), "恰好一行外置记录");
        assertEquals(UploadedFileStore.TOOL_RESULT_MODULE, rows.get(0).module());
        assertTrue(rows.get(0).extractedText().contains("长长长"),
                "外置行保留子代理原文");
        assertEquals(300, rows.get(0).textLen());

        // supervisor 收敛后的最终回答在场（父图正常走完，未被摘要块干扰）。
        assertTrue(result.messages().stream().anyMatch(
                m -> m instanceof AiMessage ai && "final: 收尾".equals(ai.text())));
    }
}
