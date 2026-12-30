package io.github.paopaonb666.agentbase.core.storage.tree;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;

import io.github.paopaonb666.agentbase.core.context.ContextEngine;
import io.github.paopaonb666.agentbase.core.storage.MessageNodeRecord;

/**
 * 消息树的纯函数层（ADR-013 Java 对等移植，对应 Python {@code storage/tree.py}
 * 的无副作用段落）：消息 ↔ 树节点转换、children 索引、祖先路径装配。
 *
 * <p><b>Java 侧身份差异（登记 docs/reference-differences.md）</b>：langchain4j
 * 1.4.0 的 {@code ChatMessage} 没有 id（builder 也不接受）——Python 侧的
 * msg_id 精确判重在本侧退化为 <b>role+content 对齐游标</b>（回写钩子从
 * 锚点起逐条与树路径比对，第一条不匹配处即待追加尾部）。"重新生成出完全
 * 相同回复"的内容歧义在 Java 侧存在：歧义时游标匹配路径上最后一条同内容
 * 节点（通常是本轮叶子），同线程内长回复完全相同的概率可忽略；物化重建
 * 不依赖判重（整行覆盖语义），无歧义面。
 *
 * <p>转换保真：AI 消息的工具调用清单序列化进 {@code toolCallsJson}；tool
 * 消息靠 {@code toolCallId}/{@code name} 配对；多段 human content（vision
 * 图片块）以 {@code [{"type":"text",...},{"type":"image_url","url":...}]}
 * 形状存进 {@code content} 且 {@code contentJson=true}（写入侧手工序列化、
 * 读取侧同形状解析——自洽往返，不依赖 jackson 对 langchain4j POJO 的反射
 * 形状）。
 */
public final class TreeNodes {

    /** 树结构错误（节点不存在 / 路径断裂 / 环）；路由层映射 404/400。 */
    public static final class TreeError extends IllegalArgumentException {
        public TreeError(String message) {
            super(message);
        }
    }

    private TreeNodes() {
    }

    /** 节点 id（uuid4 hex32，与 memory_id 同风格）。 */
    public static String newNodeId() {
        return java.util.UUID.randomUUID().toString().replace("-", "");
    }

    /** 消息身份比对键（Java 无消息 id 的判重退化，见类注释）。 */
    public static String identityKey(ChatMessage message) {
        String text = ContextEngine.contentText(message);
        return message.type() + ":" + (text == null ? "" : text);
    }

    /** 节点身份比对键（与 {@link #identityKey} 同口径）。 */
    public static String identityKey(MessageNodeRecord node) {
        return switch (node.role()) {
            case "human" -> "USER:" + (node.content() == null ? "" : node.content());
            case "ai" -> "AI:" + (node.content() == null ? "" : node.content());
            case "tool" -> "TOOL_EXECUTION_RESULT:" + (node.content() == null ? "" : node.content());
            default -> node.role() + ":" + node.content();
        };
    }

    // ── 消息 → 节点 ─────────────────────────────────────────────────

    /**
     * 把一条聊天消息转为树节点；SystemMessage（注入段）返回 null——树只存
     * 对话面（human/ai/tool），注入不落树（与 Python 注入过滤一致）。
     */
    public static MessageNodeRecord fromChatMessage(ChatMessage message, String threadId,
                                                    String parentId, int seq) {
        return fromChatMessage(message, threadId, parentId, seq, "[]");
    }

    /** 同上（human 节点可携带附件元数据 JSON——树历史的 attachments 链路）。 */
    public static MessageNodeRecord fromChatMessage(ChatMessage message, String threadId,
                                                    String parentId, int seq,
                                                    String attachmentsJson) {
        return fromChatMessage(message, threadId, parentId, seq, attachmentsJson, null);
    }

    /** 同上，允许调用方指定确定性 nodeId（/v1/runs 以 run_id 派生 human 节点 id）。 */
    public static MessageNodeRecord fromChatMessage(ChatMessage message, String threadId,
                                                    String parentId, int seq,
                                                    String attachmentsJson, String explicitNodeId) {
        double now = System.currentTimeMillis() / 1000.0;
        String nodeId = explicitNodeId == null || explicitNodeId.isEmpty()
                ? newNodeId() : explicitNodeId;
        if (message instanceof UserMessage user) {
            boolean multi = user.contents() != null && user.contents().size() > 1;
            if (!multi) {
                String content = user.singleText() == null ? "" : user.singleText();
                return MessageNodeRecord.alive(nodeId, threadId, parentId, "human",
                        content, false, "[]", "", "", "", attachmentsJson, "", false, false,
                        now, seq, "");
            }
            List<Map<String, Object>> segments = new ArrayList<>();
            for (Content part : user.contents()) {
                if (part instanceof TextContent text) {
                    Map<String, Object> seg = new LinkedHashMap<>();
                    seg.put("type", "text");
                    seg.put("text", text.text() == null ? "" : text.text());
                    segments.add(seg);
                } else if (part instanceof ImageContent image) {
                    Map<String, Object> seg = new LinkedHashMap<>();
                    seg.put("type", "image_url");
                    seg.put("url", image.image() == null || image.image().url() == null
                            ? "" : image.image().url().toString());
                    segments.add(seg);
                } else {
                    Map<String, Object> seg = new LinkedHashMap<>();
                    seg.put("type", part.type().name());
                    segments.add(seg);
                }
            }
            return MessageNodeRecord.alive(nodeId, threadId, parentId, "human",
                    toJson(segments), true, "[]", "", "", "", attachmentsJson, "", false, false,
                    now, seq, "");
        }
        if (message instanceof AiMessage ai) {
            String toolCalls = "[]";
            if (ai.hasToolExecutionRequests()) {
                List<Map<String, Object>> calls = new ArrayList<>();
                for (ToolExecutionRequest tc : ai.toolExecutionRequests()) {
                    Map<String, Object> call = new LinkedHashMap<>();
                    call.put("id", tc.id() == null ? "" : tc.id());
                    call.put("name", tc.name() == null ? "" : tc.name());
                    call.put("arguments", tc.arguments() == null ? "" : tc.arguments());
                    calls.add(call);
                }
                toolCalls = toJson(calls);
            }
            String text = ContextEngine.contentText(ai);
            return MessageNodeRecord.alive(nodeId, threadId, parentId, "ai",
                    text == null ? "" : text, false, toolCalls, "", "", "", "", "",
                    false, false, now, seq, "");
        }
        if (message instanceof ToolExecutionResultMessage tool) {
            return MessageNodeRecord.alive(nodeId, threadId, parentId, "tool",
                    tool.text() == null ? "" : tool.text(), false, "",
                    tool.id() == null ? "" : tool.id(),
                    tool.toolName() == null ? "" : tool.toolName(),
                    "", "", "", false, false, now, seq, "");
        }
        return null; // SystemMessage / 其他：不落树
    }

    // ── 节点 → 消息 ─────────────────────────────────────────────────

    /** 把树节点重建为聊天消息；未知角色返回 null。 */
    public static ChatMessage toChatMessage(MessageNodeRecord node) {
        return switch (node.role()) {
            case "human" -> humanMessage(node);
            case "ai" -> aiMessage(node);
            case "tool" -> ToolExecutionResultMessage.from(
                    node.toolCallId() == null ? "" : node.toolCallId(),
                    node.name() == null ? "" : node.name(),
                    node.content() == null ? "" : node.content());
            default -> null;
        };
    }

    private static UserMessage humanMessage(MessageNodeRecord node) {
        String content = node.content() == null ? "" : node.content();
        if (!node.contentJson()) {
            return UserMessage.from(content);
        }
        List<Content> parts = new ArrayList<>();
        for (Map<?, ?> seg : fromJsonList(content)) {
            Object typeVal = seg.get("type");
            String type = typeVal == null ? "text" : String.valueOf(typeVal);
            if ("image_url".equals(type)) {
                Object urlVal = seg.get("url");
                parts.add(ImageContent.from(urlVal == null ? "" : String.valueOf(urlVal)));
            } else {
                Object textVal = seg.get("text");
                parts.add(TextContent.from(textVal == null ? "" : String.valueOf(textVal)));
            }
        }
        return parts.isEmpty() ? UserMessage.from(content) : UserMessage.from(parts);
    }

    private static AiMessage aiMessage(MessageNodeRecord node) {
        String content = node.content() == null ? "" : node.content();
        String toolCallsJson = node.toolCallsJson();
        boolean hasCalls = toolCallsJson != null && !toolCallsJson.isBlank()
                && !"[]".equals(toolCallsJson);
        if (!hasCalls) {
            return content.isEmpty() ? AiMessage.builder().build() : AiMessage.from(content);
        }
        List<ToolExecutionRequest> calls = new ArrayList<>();
        for (Map<?, ?> call : fromJsonList(toolCallsJson)) {
            Object args = call.get("arguments");
            calls.add(ToolExecutionRequest.builder()
                    .id(String.valueOf(call.get("id")))
                    .name(String.valueOf(call.get("name")))
                    .arguments(args == null ? "" : String.valueOf(args))
                    .build());
        }
        return content.isEmpty()
                ? AiMessage.builder().toolExecutionRequests(calls).build()
                : AiMessage.builder().text(content).toolExecutionRequests(calls).build();
    }

    // ── 树结构 ──────────────────────────────────────────────────────

    /** parentId → 孩子列表（按 seq 升序；null 键 = 根）。 */
    public static Map<String, List<MessageNodeRecord>> childrenIndex(List<MessageNodeRecord> nodes) {
        Map<String, List<MessageNodeRecord>> index = new HashMap<>();
        for (MessageNodeRecord node : nodes) {
            index.computeIfAbsent(node.parentId(), k -> new ArrayList<>()).add(node);
        }
        for (List<MessageNodeRecord> children : index.values()) {
            children.sort((a, b) -> Integer.compare(a.seq(), b.seq()));
        }
        return index;
    }

    /**
     * 从根到 {@code leafId} 的祖先路径（含叶；parent 链为单一权威——设计
     * 原则②）。链断裂或成环抛 {@link TreeError}。
     */
    public static List<MessageNodeRecord> buildPath(List<MessageNodeRecord> nodes, String leafId) {
        Map<String, MessageNodeRecord> byId = new HashMap<>();
        for (MessageNodeRecord node : nodes) {
            byId.put(node.nodeId(), node);
        }
        List<MessageNodeRecord> reversed = new ArrayList<>();
        String cursor = leafId;
        int guard = nodes.size() + 1;
        while (cursor != null) {
            if (guard-- <= 0) {
                throw new TreeError("树路径成环（leaf=" + leafId + "）");
            }
            MessageNodeRecord node = byId.get(cursor);
            if (node == null) {
                throw new TreeError("树路径断裂（节点不存在：" + cursor + "）");
            }
            reversed.add(node);
            cursor = node.parentId();
        }
        List<MessageNodeRecord> path = new ArrayList<>(reversed);
        java.util.Collections.reverse(path);
        return path;
    }

        /** 历史接口的节点序列化（形状与 _serialize_message 对齐 + node_id）。 */
        public static Map<String, Object> serializeHistoryNode(MessageNodeRecord node) {
            String text = nodeText(node);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("node_id", node.nodeId());
            if (node.label() != null && !node.label().isEmpty()) {
                out.put("label", node.label());
            }
            if (node.starred()) {
                out.put("starred", Boolean.TRUE);
            }
            switch (node.role()) {
                case "human" -> {
                    out.put("role", "human");
                    out.put("content", text);
                    List<Map<?, ?>> attachments =
                        TreeNodes.fromJsonList(node.attachmentsJson() == null
                                ? "[]" : node.attachmentsJson());
                    if (!attachments.isEmpty()) {
                        out.put("attachments", attachments);
                    }
                    return out;
                }
                case "ai" -> {
                    out.put("role", "assistant");
                    out.put("content", text);
                    List<Map<?, ?>> rawCalls =
                        TreeNodes.fromJsonList(node.toolCallsJson() == null
                                ? "[]" : node.toolCallsJson());
                    List<Map<String, Object>> clean = new ArrayList<>();
                    for (Map<?, ?> tc : rawCalls) {
                        Object id = tc.get("id");
                        if (id != null && !String.valueOf(id).isEmpty()) {
                            Map<String, Object> cleanCall = new LinkedHashMap<>();
                            cleanCall.put("id", String.valueOf(id));
                            cleanCall.put("name", String.valueOf(tc.get("name")));
                            cleanCall.put("args", tc.get("args") == null ? Map.of() : tc.get("args"));
                            clean.add(cleanCall);
                        }
                    }
                    if (!clean.isEmpty()) {
                        out.put("tool_calls", clean);
                    }
                    return out;
                }
                case "tool" -> {
                    out.put("role", "tool");
                    out.put("name", node.name() == null ? "" : node.name());
                    out.put("content", text);
                    out.put("tool_call_id", node.toolCallId() == null ? "" : node.toolCallId());
                    out.put("status", "error".equals(node.status()) ? "error" : "ok");
                    return out;
                }
                default -> {
                    return out;
                }
            }
        }

        /** 历史接口复用入口（AgentsRoutes.threadHistory 的迁移分支调用）。 */
        public static List<Map<String, Object>> historyNodes(List<MessageNodeRecord> path) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (MessageNodeRecord node : path) {
                out.add(serializeHistoryNode(node));
            }
            return out;
        }
    /** 存储角色 → 前端命名（树/历史 API 与前端一致：ai → assistant）。 */
    public static String frontRole(String role) {
        return "ai".equals(role) ? "assistant" : role;
    }

    /** 节点展示文本（多段 content 提取 text 段拼接）。 */
    public static String nodeText(MessageNodeRecord node) {
        String content = node.content() == null ? "" : node.content();
        if (!node.contentJson()) {
            return content;
        }
        StringBuilder text = new StringBuilder();
        for (Map<?, ?> seg : fromJsonList(content)) {
            Object value = seg.get("text");
            if (value != null) {
                if (text.length() > 0) {
                    text.append(' ');
                }
                text.append(value);
            }
        }
        return text.toString();
    }

    // ── JSON 小工具（jackson 已在类路径） ───────────────────────────

    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /** 序列化为 JSON 文本；不可序列化内容降级为空数组（树写入绝不因内容炸）。 */
    public static String toJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            return "[]";
        }
    }

    /** 解析 JSON 数组为 Map 列表；畸形输入返回空列表（读侧容忍）。 */
    public static List<Map<?, ?>> fromJsonList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return MAPPER.readValue(json,
                    MAPPER.getTypeFactory().constructCollectionType(List.class, Map.class));
        } catch (Exception e) {
            return List.of();
        }
    }
}
