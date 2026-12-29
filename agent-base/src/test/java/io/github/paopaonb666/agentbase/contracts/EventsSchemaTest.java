package io.github.paopaonb666.agentbase.contracts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import io.github.paopaonb666.agentbase.entrypoints.server.ErrorCode;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SSE 契约门禁（W0）：{@code contracts/events.schema.json}（JSON Schema
 * draft 2020-12，严格）逐类型校验 {@link Events} 的真实 Jackson 序列化结果。
 *
 * <p>覆盖 8 个封闭事件类型与枚举分支：step running/completed/error、tool_call
 * start/end × ok/timeout/error/invalid、plan 四态与任务四态、done 全部 8 个
 * termination（含旧单参无 termination）、error 带/不带 code、sources/ping/delta。
 * 另做负向断言（未知字段、非法枚举、错误类型必须被 Schema 拒绝），确保门禁
 * 不是空转。
 */
class EventsSchemaTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonSchema loadSchema() throws Exception {
        Path root = ContractsOpenApiCoverageTest.repoRoot();
        JsonNode schemaNode = MAPPER.readTree(
                Files.readString(root.resolve("contracts/events.schema.json"), StandardCharsets.UTF_8));
        JsonSchemaFactory factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
        return factory.getSchema(schemaNode);
    }

    private static void assertValid(JsonSchema schema, Object event) throws Exception {
        String json = Events.dataJson(event);
        JsonNode node = MAPPER.readTree(json);
        Set<ValidationMessage> errors = schema.validate(node);
        assertTrue(errors.isEmpty(), () -> "事件不符合 events.schema.json: " + json + " -> " + errors);
        assertEquals(Events.typeOf(event), node.get("type").asText(),
                () -> "Events.typeOf 与 JSON type 不一致：" + json);
    }

    private static void assertInvalid(JsonSchema schema, String json) throws Exception {
        Set<ValidationMessage> errors = schema.validate(MAPPER.readTree(json));
        assertFalse(errors.isEmpty(), () -> "Schema 应拒绝但通过了: " + json);
    }

    private static Map<String, Object> args() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("query", "agent-base");
        m.put("limit", 3);
        return m;
    }

    private static List<Events.PlanTask> planTasks() {
        List<Events.PlanTask> tasks = new ArrayList<>();
        tasks.add(new Events.PlanTask(1, "拆解", "pending"));
        tasks.add(new Events.PlanTask(2, "执行", "running"));
        tasks.add(new Events.PlanTask(3, "汇总", "done"));
        tasks.add(new Events.PlanTask(4, "校验", "failed"));
        return tasks;
    }

    @Test
    void schemaCoversAllEightEventTypesAndEnumBranches() throws Exception {
        JsonSchema schema = loadSchema();
        List<Object> events = new ArrayList<>();

        events.add(new Events.PingEvent());

        events.add(new Events.RunEvent("run-1", 1, "2026-12-29T00:00:00Z"));
        events.add(new Events.RunEvent("run-2", 3, "2026-12-29T01:02:03.456Z"));

        events.add(new Events.StepEvent("chat", "running", null));
        events.add(new Events.StepEvent("chat", "completed", null));
        events.add(new Events.StepEvent("chat", "error", "node failed"));
        events.add(new Events.StepEvent("approval", "running", "waiting for approval"));
        events.add(new Events.StepEvent("steer", "completed", "injected_messages=1"));

        events.add(new Events.DeltaEvent(""));
        events.add(new Events.DeltaEvent("你好"));

        events.add(new Events.SourcesEvent(List.of(
                new Events.Source("标题", "https://example.com/a"),
                new Events.Source("", ""))));

        for (Events.RunTermination termination : Events.RunTermination.values()) {
            events.add(new Events.DoneEvent("chat:thread-1", termination));
        }
        events.add(new Events.DoneEvent("chat:thread-1"));
        for (Events.RunTermination termination : Events.RunTermination.values()) {
            events.add(new Events.DoneEvent("chat:thread-1", termination, "run-1"));
        }

        events.add(new Events.ErrorEvent("boom"));
        events.add(new Events.ErrorEvent("boom", ErrorCode.INTERNAL_ERROR.wire()));
        events.add(new Events.ErrorEvent("llm down", ErrorCode.LLM_UNAVAILABLE.wire()));
        for (ErrorCode code : ErrorCode.values()) {
            events.add(new Events.ErrorEvent("code=" + code.wire(), code.wire()));
            events.add(new Events.ErrorEvent("code=" + code.wire(), code.wire(), "run-1"));
        }
        events.add(new Events.ErrorEvent("boom", null, "run-1"));

        events.add(new Events.ToolCallEvent("call-1", "web_search", "start", args(), null, null, null, null));
        events.add(new Events.ToolCallEvent("call-1", "web_search", "end", args(), "结果", "ok", 12, null));
        events.add(new Events.ToolCallEvent("call-2", "web_search", "end", args(), null, "timeout", 30000, "timeout"));
        events.add(new Events.ToolCallEvent("call-3", "calculator", "end", Map.of(), null, "error", 5, "bad args"));
        events.add(new Events.ToolCallEvent("call-4", "calculator", "end", Map.of(), null, "invalid", 0, "invalid args"));

        for (String status : List.of("created", "progress", "replanned", "done")) {
            events.add(new Events.PlanEvent(status, planTasks(), null));
            events.add(new Events.PlanEvent(status, planTasks(), "detail-" + status));
        }
        events.add(new Events.PlanEvent("progress", List.of(), null));

        for (Object event : events) {
            assertValid(schema, event);
        }
    }

    @Test
    void schemaRejectsUnknownFieldsAndWrongTypes() throws Exception {
        JsonSchema schema = loadSchema();
        assertInvalid(schema, "{\"type\":\"ping\",\"extra\":1}");
        assertInvalid(schema, "{\"type\":\"delta\",\"content\":1}");
        assertInvalid(schema, "{\"type\":\"delta\"}");
        assertInvalid(schema, "{\"type\":\"step\",\"name\":\"chat\",\"status\":\"bogus\",\"detail\":null}");
        assertInvalid(schema, "{\"type\":\"done\",\"thread_id\":\"t\",\"termination\":\"bogus\"}");
        assertInvalid(schema, "{\"type\":\"done\",\"thread_id\":\"t\",\"termination\":1}");
        assertInvalid(schema, "{\"type\":\"error\",\"message\":\"x\",\"code\":\"not_a_code\"}");
        assertInvalid(schema, "{\"type\":\"tool_call\",\"call_id\":\"c\",\"name\":\"n\",\"phase\":\"middle\","
                + "\"args\":null,\"result\":null,\"status\":null,\"duration_ms\":null,\"error\":null}");
        assertInvalid(schema, "{\"type\":\"plan\",\"status\":\"created\",\"plan\":[{\"id\":1,\"goal\":\"g\","
                + "\"status\":\"unknown\"}],\"detail\":null}");
        assertInvalid(schema, "{\"type\":\"sources\",\"sources\":[{\"title\":\"t\"}]}");
        assertInvalid(schema, "{\"type\":\"unknown\"}");
        // 缺必填字段（每个封闭类型的 required 都必须生效）
        assertInvalid(schema, "{\"type\":\"step\",\"name\":\"chat\",\"status\":\"running\"}");
        assertInvalid(schema, "{\"type\":\"tool_call\",\"call_id\":\"c\",\"name\":\"n\",\"phase\":\"start\","
                + "\"args\":null,\"result\":null,\"status\":null,\"duration_ms\":null}");
        assertInvalid(schema, "{\"type\":\"plan\",\"status\":\"created\",\"plan\":[]}");
        assertInvalid(schema, "{\"type\":\"sources\"}");
        assertInvalid(schema, "{\"type\":\"done\",\"termination\":\"done\"}");
        assertInvalid(schema, "{\"type\":\"error\"}");
        assertInvalid(schema, "{\"type\":\"run\",\"run_id\":\"r\",\"attempt\":0,\"started_at\":\"t\"}");
        assertInvalid(schema, "{\"type\":\"run\",\"run_id\":\"r\",\"attempt\":1}");
        assertInvalid(schema, "{\"type\":\"run\",\"run_id\":\"r\",\"attempt\":1,\"started_at\":\"t\",\"extra\":1}");
        assertInvalid(schema, "{\"type\":\"done\",\"thread_id\":\"t\",\"run_id\":1}");
    }
}
