package io.github.paopaonb666.agentbase.modules.miner.graph;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.text.JsonBlocks;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * miner 的结构化调用（ADR-014）：JSON Schema 提示 + 平衡括号解析。
 *
 * <p>Python 侧首选原生 {@code with_structured_output(method="function_calling")}，
 * 协议级 400 时降级为 JSON Schema 提示 + 文本解析。Java 侧直接走等价的
 * JSON Schema 提示路径（统一经 {@link AgentModule.ModuleContext#llm()} 的
 * {@code invoke}，usage 观测与弹性包装照常生效），解析用
 * {@link JsonBlocks#firstBalancedObject} 容忍围栏与前后散文。
 */
public final class MinerStructured {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 降级头常量前缀缓存（目录 #61/#69/#70）：同一 schema 只构建一次。 */
    private static final Map<String, String> HEADER_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    public static final String SEED_PLAN_SCHEMA =
            "{\"properties\":{\"queries\":{\"description\":\"互补的中文搜索查询列表（不同批次/地域/子类各来一条）\","
                    + "\"items\":{\"type\":\"string\"},\"minItems\":1,\"type\":\"array\"}},"
                    + "\"required\":[\"queries\"],\"type\":\"object\"}";

    public static final String CANDIDATE_LIST_SCHEMA =
            "{\"properties\":{\"candidates\":{\"items\":{\"properties\":{"
                    + "\"name\":{\"description\":\"人物姓名\",\"type\":\"string\"},"
                    + "\"source_url\":{\"default\":\"\",\"description\":\"支撑该候选的来源链接（http/https）\",\"type\":\"string\"},"
                    + "\"unit\":{\"default\":\"\",\"description\":\"所属单位（未知留空串）\",\"type\":\"string\"}},"
                    + "\"required\":[\"name\"],\"type\":\"object\"},\"type\":\"array\"}},"
                    + "\"type\":\"object\"}";

    public static final String RECORD_DRAFT_SCHEMA =
            "{\"properties\":{"
                    + "\"advisor\":{\"description\":\"导师（仅当正文明确'师从/导师为'时填写）\",\"type\":\"string\"},"
                    + "\"category\":{\"description\":\"入选类别（如科技创新领军人才）\",\"type\":\"string\"},"
                    + "\"confidence\":{\"default\":\"低\",\"description\":\"信息置信度\",\"enum\":[\"高\",\"中\",\"低\"],\"type\":\"string\"},"
                    + "\"name\":{\"description\":\"姓名\",\"type\":\"string\"},"
                    + "\"notes\":{\"description\":\"歧义、冲突或需要人工复核的说明\",\"type\":\"string\"},"
                    + "\"position\":{\"description\":\"职务/职称\",\"type\":\"string\"},"
                    + "\"research_field\":{\"description\":\"研究领域\",\"type\":\"string\"},"
                    + "\"unit\":{\"description\":\"单位（全称）\",\"type\":\"string\"},"
                    + "\"year\":{\"description\":\"入选年份或批次（原文表述）\",\"type\":\"string\"}},"
                    + "\"required\":[\"name\"],\"type\":\"object\"}";

    private MinerStructured() {}

    /** 调用模型并解析出 JSON 对象；任何失败抛异常（调用方按阶段降级）。 */
    public static JsonNode invoke(AgentModule.ModuleContext ctx, String schemaJson, String prompt) {
        String header = HEADER_CACHE.computeIfAbsent(schemaJson,
                schema -> "只输出一个符合以下 JSON Schema 的 JSON 对象，"
                        + "不要输出任何其他文字（不要 markdown 围栏）：\n" + schema + "\n\n");
        AiMessage reply = ctx.llm().invoke(List.<ChatMessage>of(UserMessage.from(header + prompt)));
        String raw = reply == null || reply.text() == null ? "" : reply.text();
        String block = JsonBlocks.firstBalancedObject(raw);
        if (block == null) {
            throw new IllegalStateException("model output is not a JSON object");
        }
        try {
            JsonNode node = MAPPER.readTree(block);
            if (node == null || !node.isObject()) {
                throw new IllegalStateException("model output is not a JSON object");
            }
            return node;
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("model output is not valid JSON: " + e.getMessage(), e);
        }
    }

    public static List<String> parseSeedPlan(JsonNode node) {
        JsonNode queries = node.get("queries");
        if (queries == null || !queries.isArray() || queries.isEmpty()) {
            throw new IllegalStateException("queries must be a non-empty list");
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : queries) {
            if (item != null && item.isTextual()) {
                String value = item.asText().strip();
                if (!value.isEmpty()) {
                    out.add(value);
                }
            }
        }
        if (out.isEmpty()) {
            throw new IllegalStateException("queries must be a non-empty list");
        }
        return out;
    }

    public record CandidateDraft(String name, String unit, String sourceUrl) {}

    public static List<CandidateDraft> parseCandidateList(JsonNode node) {
        JsonNode candidates = node.get("candidates");
        List<CandidateDraft> out = new ArrayList<>();
        if (candidates == null || !candidates.isArray()) {
            return out;
        }
        for (JsonNode item : candidates) {
            if (item == null || !item.isObject()) {
                throw new IllegalStateException("candidate must be an object");
            }
            JsonNode nameNode = item.get("name");
            if (nameNode == null || !nameNode.isTextual()) {
                throw new IllegalStateException("candidate.name is required");
            }
            String name = nameNode.asText().strip();
            String unit = textOrEmpty(item.get("unit"));
            String sourceUrl = textOrEmpty(item.get("source_url"));
            out.add(new CandidateDraft(name, unit, sourceUrl));
        }
        return out;
    }

    /** 解析 RecordDraft：缺失字段省略键（exclude_none 语义），confidence 默认低。 */
    public static Map<String, Object> parseRecordDraft(JsonNode node) {
        JsonNode nameNode = node.get("name");
        if (nameNode == null || !nameNode.isTextual()) {
            throw new IllegalStateException("record.name is required");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", nameNode.asText());
        for (String field : List.of("unit", "year", "category", "research_field",
                "position", "advisor", "notes")) {
            JsonNode value = node.get(field);
            if (value != null && !value.isNull()) {
                if (!value.isTextual()) {
                    throw new IllegalStateException("record." + field + " must be a string");
                }
                out.put(field, value.asText());
            }
        }
        String confidence = "低";
        JsonNode confidenceNode = node.get("confidence");
        if (confidenceNode != null && !confidenceNode.isNull()) {
            if (!confidenceNode.isTextual()) {
                throw new IllegalStateException("record.confidence must be a string");
            }
            confidence = confidenceNode.asText();
            if (!List.of("高", "中", "低").contains(confidence)) {
                throw new IllegalStateException("record.confidence must be 高/中/低");
            }
        }
        out.put("confidence", confidence);
        return out;
    }

    private static String textOrEmpty(JsonNode node) {
        if (node == null || node.isNull()) {
            return "";
        }
        if (!node.isTextual()) {
            throw new IllegalStateException("field must be a string");
        }
        return node.asText().strip();
    }
}
