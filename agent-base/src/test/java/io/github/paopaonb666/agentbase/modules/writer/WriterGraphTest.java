package io.github.paopaonb666.agentbase.modules.writer;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.InMemoryCheckpointer;
import io.github.paopaonb666.agentbase.core.graph.RunConfig;
import io.github.paopaonb666.agentbase.core.llm.ModelRuntime;
import io.github.paopaonb666.agentbase.core.tools.AgentTool;
import io.github.paopaonb666.agentbase.modules.writer.graph.WriterGraphs;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WriterGraphTest {

    private static final class CapturingModel implements ModelRuntime {
        List<ToolSpecification> tools;
        List<ChatMessage> messages;

        @Override public dev.langchain4j.model.chat.ChatModel chat() { throw new UnsupportedOperationException(); }
        @Override public dev.langchain4j.model.chat.StreamingChatModel streaming() { return null; }
        @Override public AiMessage stream(List<ChatMessage> messages, List<ToolSpecification> tools,
                                          Consumer<String> onDelta) {
            this.messages = List.copyOf(messages);
            this.tools = tools;
            return AiMessage.from("写好了");
        }
        @Override public AiMessage invoke(List<ChatMessage> messages) { throw new UnsupportedOperationException(); }
    }

    private static AgentTool stubTool() {
        return new AgentTool() {
            @Override public String name() { return "probe"; }
            @Override public String description() { return "writer 禁用工具测试桩"; }
            @Override public ToolSpecification specification() {
                return ToolSpecification.builder().name(name()).description(description())
                        .parameters(dev.langchain4j.model.chat.request.json.JsonObjectSchema.builder().build())
                        .build();
            }
            @Override public String call(String argsJson, ToolContext ctx) { return "ok"; }
        };
    }

    @Test
    void writerGraphDisablesToolLoopExplicitly() {
        CapturingModel model = new CapturingModel();
        AgentModule.ModuleContext ctx = new AgentModule.ModuleContext(
                new Settings(), model, new InMemoryCheckpointer(), List.of(stubTool()), null, null);
        CompiledGraph graph = WriterGraphs.buildWriterGraph(ctx);
        graph.stream(new GraphState(List.of(UserMessage.from("写一段介绍")), Map.of()),
                new RunConfig("writer:t1", "u1", 25), e -> { });

        assertTrue(model.tools != null && model.tools.isEmpty(),
                "目录 #51：writer 传 tools=[] 显式禁用工具循环");
        assertEquals(2, model.messages.size());
        assertTrue(model.messages.get(0) instanceof SystemMessage);
        assertEquals(WriterGraphs.WRITER_PROMPT, ((SystemMessage) model.messages.get(0)).text());
    }
}
