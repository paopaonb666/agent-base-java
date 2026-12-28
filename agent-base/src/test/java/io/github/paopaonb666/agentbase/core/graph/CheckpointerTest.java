package io.github.paopaonb666.agentbase.core.graph;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.config.Settings;
import org.junit.jupiter.api.Test;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * checkpointer 存储往返测试：工厂分派、put/get/delete/listThreadIds/healthy
 * 生命周期、含 tool_calls 的 AiMessage 与多段 UserMessage（文本 + 图片块）
 * 的序列化往返。ADR-016 起 sqlite 后端已移除；MySQL 需活体服务器，由集成
 * 环境覆盖。
 */
class CheckpointerTest {

    // ── 工厂 ─────────────────────────────────────────────────────────

    @Test
    void factoryBuildsMemoryBackend() {
        Settings settings = new Settings();
        settings.checkpointer.backend = "memory";
        assertInstanceOf(InMemoryCheckpointer.class, CheckpointerFactory.build(settings));
    }

    @Test
    void factoryRejectsUnknownBackend() {
        Settings settings = new Settings();
        settings.checkpointer.backend = "redis";
        // 文案对齐 Python build_checkpointer 的语义。
        Settings.SettingsError error = assertThrows(Settings.SettingsError.class,
                () -> CheckpointerFactory.build(settings));
        assertTrue(error.getMessage().contains("unknown CHECKPOINTER_BACKEND"));
    }

    // ── 往返与生命周期 ───────────────────────────────────────────────

    @Test
    void memoryRoundtripAndLifecycle() {
        try (InMemoryCheckpointer checkpointer = new InMemoryCheckpointer()) {
            roundtripAndLifecycle(checkpointer);
        }
    }

    // ── 共享断言 ─────────────────────────────────────────────────────

    private void roundtripAndLifecycle(Checkpointer checkpointer) {
        assertNull(checkpointer.get("chat:t1"));

        GraphState original = sampleState();
        checkpointer.put("chat:t1", original);

        GraphState restored = checkpointer.get("chat:t1");
        assertNotNull(restored);
        // 序列化层面逐字段对齐（含 tool_calls 与多段 content 的消息形态）。
        assertEquals(GraphStateJson.toJson(original), GraphStateJson.toJson(restored));

        // 重复 put 覆盖（upsert 语义）。
        checkpointer.put("chat:t1", new GraphState(
                List.of(UserMessage.from("覆盖后的内容")), Map.of()));
        assertEquals(GraphStateJson.toJson(new GraphState(
                        List.of(UserMessage.from("覆盖后的内容")), Map.of())),
                GraphStateJson.toJson(checkpointer.get("chat:t1")));

        assertNull(checkpointer.get("chat:absent"));

        checkpointer.put("chat:t2", new GraphState(
                List.of(UserMessage.from("第二条")), Map.of()));
        List<String> ids = checkpointer.listThreadIds();
        assertTrue(ids.contains("chat:t1"));
        assertTrue(ids.contains("chat:t2"));

        checkpointer.deleteThread("chat:t1");
        assertNull(checkpointer.get("chat:t1"));
        assertFalse(checkpointer.listThreadIds().contains("chat:t1"));

        assertTrue(checkpointer.healthy());
    }

    /** 覆盖全部消息形态与 extra 通道的样本状态。 */
    private static GraphState sampleState() {
        List<ChatMessage> messages = List.of(
                SystemMessage.from("你是助手"),
                // 多段 content（文本 + 图片块）：UserMessage 的多模态形态。
                UserMessage.from(List.of(
                        TextContent.from("看这张图"),
                        ImageContent.from("aGVsbG8=", "image/png"))),
                // AiMessage 带 tool_calls：工具往返的请求侧。
                AiMessage.from("我先查一下", List.of(ToolExecutionRequest.builder()
                        .id("call-1").name("calculator").arguments("{\"a\":1,\"b\":2}")
                        .build())),
                // 工具结果侧。
                ToolExecutionResultMessage.from("call-1", "calculator", "3"));
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("tasks", List.of(Map.of("id", 1, "goal", "查天气", "status", "pending")));
        extra.put("cursor", 2);
        extra.put("replans", 0);
        return new GraphState(messages, extra);
    }

    @Test
    void inMemoryHealthyFlipsFalseAfterClose() {
        // A-#230：真实健康信号——关闭前恒绿（进程内存），close 后翻 false
        //（关闭后的 put/get 属编程错误而非健康）。
        InMemoryCheckpointer checkpointer = new InMemoryCheckpointer();
        assertTrue(checkpointer.healthy());
        checkpointer.close();
        assertFalse(checkpointer.healthy());
    }
}
