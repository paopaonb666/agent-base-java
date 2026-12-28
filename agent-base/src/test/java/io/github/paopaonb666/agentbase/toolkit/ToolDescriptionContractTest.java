package io.github.paopaonb666.agentbase.toolkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.tools.AgentTool;
import io.github.paopaonb666.agentbase.modules.chat.ChatModule;
import io.github.paopaonb666.agentbase.modules.hello.HelloModule;
import io.github.paopaonb666.agentbase.modules.planner.PlannerModule;
import io.github.paopaonb666.agentbase.modules.writer.WriterModule;
import io.github.paopaonb666.agentbase.toolkit.search.WebSearchTool;

/**
 * 工具描述三段式契约（roadmap #24）：全部装配可见工具的 description
 * 非空且信息量达标（≥ 30 字符）；echo 样板工具不再出现在 ChatModule
 * 默认装配；web_search 的 description 与 Python 侧 docstring 逐字一致
 * （豁免项锁定——它沿用 chat-agent 验证过的 Query 生成规范，改文案即
 * 破坏一致性承诺）。MCP 工具透传 server 侧描述，不进默认装配，无断言。
 */
class ToolDescriptionContractTest {

    /** 基座全部默认装配可见的工具：工具库 + 各模块 getTools 贡献。 */
    private static List<AgentTool> allAssembledTools() {
        List<AgentTool> tools = new ArrayList<>(Toolkits.buildToolkitTools(new Settings()));
        // web_search 默认不在 TOOLKIT_ENABLED，但一旦启用就进池——描述
        // 契约对它同样生效（豁免的是"三段式升级"，不是"信息量下限"）。
        // 测试路径直构（manager/cache 不参与 description）。
        tools.add(new WebSearchTool(null, null, 30.0));
        tools.addAll(new ChatModule().getTools());
        tools.addAll(new WriterModule().getTools());
        tools.addAll(new PlannerModule().getTools());
        tools.addAll(new HelloModule().getTools());
        return tools;
    }

    @Test
    void assembledToolDescriptionsMeetInformationFloor() {
        for (AgentTool tool : allAssembledTools()) {
            String description = tool.description();
            assertNotNull(description, tool.name() + " description 为 null");
            assertFalse(description.isBlank(), tool.name() + " description 为空");
            assertTrue(description.codePointCount(0, description.length()) >= 30,
                    tool.name() + " description 信息量不足（≥30 字符）：" + description);
        }
    }

    @Test
    void chatModuleNoLongerShipsEchoByDefault() {
        // #24：echo 样板工具移出默认装配（EchoTool 类保留供测试/样例）。
        List<String> names = new ChatModule().getTools().stream()
                .map(AgentTool::name).toList();
        assertFalse(names.contains("echo"), "echo 不应再出现在 ChatModule 默认装配：" + names);
    }

    @Test
    void chatEchoToolEnabledByExplicitFlag() {
        String previous = System.getProperty("CHAT_ECHO_TOOL");
        try {
            System.clearProperty("CHAT_ECHO_TOOL");
            assertTrue(new ChatModule().getTools().isEmpty(), "默认不贡献 echo");
            System.setProperty("CHAT_ECHO_TOOL", "true");
            assertTrue(new ChatModule().getTools().stream()
                            .anyMatch(t -> "echo".equals(t.name())),
                    "目录 #13：CHAT_ECHO_TOOL=true 显式开启");
        } finally {
            if (previous == null) {
                System.clearProperty("CHAT_ECHO_TOOL");
            } else {
                System.setProperty("CHAT_ECHO_TOOL", previous);
            }
        }
    }

    @Test
    void webSearchDescriptionStaysVerbatimWithPythonDocstring() throws IOException {
        String docstring = readPythonDocstringBaseline();
        String javaDescription = new WebSearchTool(null, null, 30.0).description();
        assertEquals(docstring, javaDescription,
                "web_search description 必须与 Python docstring 逐字一致"
                        + "（一致性锁定，改文案需双端同步）");
    }

    /**
     * 独立仓库不再携带 Python 源码：比对基线固化为测试资源
     * {@code contracts/web_search_docstring.txt}（内容为 Python 侧
     * {@code build_web_search_tool} 的 BaseTool docstring，剥公共缩进后的
     * 逐字快照）。Python 侧改文案时同步更新该 fixture 与 Java 描述。
     */
    private static String readPythonDocstringBaseline() throws IOException {
        try (InputStream in = ToolDescriptionContractTest.class.getClassLoader()
                .getResourceAsStream("contracts/web_search_docstring.txt")) {
            if (in == null) {
                throw new IOException("找不到 contracts/web_search_docstring.txt"
                        + "（web_search 描述一致性锁定的比对基线）");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("\r\n", "\n").stripTrailing();
        }
    }
}
