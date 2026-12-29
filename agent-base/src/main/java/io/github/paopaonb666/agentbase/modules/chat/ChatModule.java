package io.github.paopaonb666.agentbase.modules.chat;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.tools.AgentTool;
import io.github.paopaonb666.agentbase.modules.chat.graph.ChatGraphs;

import java.util.List;
import java.util.Map;

/**
 * {@code ChatModule} 的 AgentModule 实现——对话样板模块（AgentModule 的
 * 参考实现）。
 *
 * <p>这是每个新模块都要照抄的模板。它完全位于 core 之外——证明模块
 * 接入时无需触碰基座代码。基座之所以能发现它，仅仅是因为 {@code chat}
 * 被列在 AGENT_MODULES 里（registry 按命名约定实例化本类）。图构建
 * 委托给 {@link ChatGraphs}。
 *
 * <p>#24 起 chat 模块不再默认贡献工具（{@code echo} 样板工具移出默认
 * 装配——它只证明"贡献 → 池 → ToolNode"往返，留在池里会占用模型的
 * 工具列表并污染真实对话）；{@link EchoTool} 类保留供测试与样例。
 */
public final class ChatModule implements AgentModule {

    @Override
    public String name() {
        return "chat";
    }

    @Override
    public String description() {
        return "Minimal conversational agent: a single LLM node over the message "
                + "history. Reference implementation of the AgentModule contract.";
    }

    @Override
    public String capabilities() {
        return "Everyday conversation and Q&A: direct answers, follow-up questions, "
                + "tool-assisted lookups. Not for multi-step task execution or "
                + "polished document deliverables.";
    }

    @Override
    public CompiledGraph buildGraph(AgentModule.ModuleContext ctx) {
        return ChatGraphs.buildChatGraph(ctx);
    }

    /**
     * 样板 echo 工具（目录 #13）不进生产默认池：它随所有模块所有轮绑定，
     * 76+208 字符的 docstring+schema 与任务无关时也逐轮白付。按
     * {@code CHAT_ECHO_TOOL=true} 显式开启（演示/回归需要端到端
     * "贡献 → 池 → ToolNode" 往返时）。
     */
    @Override
    public List<AgentTool> getTools() {
        String raw = System.getenv("CHAT_ECHO_TOOL");
        if (raw == null) {
            raw = System.getProperty("CHAT_ECHO_TOOL");
        }
        String value = raw == null ? "" : raw.strip().toLowerCase(java.util.Locale.ROOT);
        if (value.equals("1") || value.equals("true") || value.equals("yes")) {
            return List.of(new EchoTool());
        }
        return List.of();
    }

    /**
     * 样板工具（已移出默认装配，#24）：证明"贡献 → 池 → ToolNode"
     * 往返完整；保留类供测试与新模块作者参考。
     */
    public static final class EchoTool implements AgentTool {

        @Override
        public String name() {
            return "echo";
        }

        @Override
        public String description() {
            return "把给定的文本原样返回，并加上 'echo:' 前缀。"
                    + "用于证明共享工具池端到端可用的样板工具；随着模块增多，请替换为真正的模块工具。";
        }

        @Override
        public ToolSpecification specification() {
            return ToolSpecification.builder()
                    .name(name())
                    .description(description())
                    .parameters(JsonObjectSchema.builder()
                            .addStringProperty("text", "要回显的文本")
                            .required("text")
                            .build())
                    .build();
        }

        @Override
        public String call(String argsJson, ToolContext ctx) throws Exception {
            Map<String, Object> args = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(argsJson == null ? "{}" : argsJson,
                            new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
            Object text = args.get("text");
            return "echo: " + (text == null ? "" : text);
        }
    }
}
