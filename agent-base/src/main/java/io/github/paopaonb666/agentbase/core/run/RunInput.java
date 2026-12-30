package io.github.paopaonb666.agentbase.core.run;

import java.util.List;

/**
 * 创建 run 时的输入快照（W4）：与 runs 行同事务落库（run_inputs 表），
 * 供 inline 执行器 / queue worker 在新 run 首轮 apply(input) 时重建用户消息。
 */
public record RunInput(
        String runId,
        String message,
        List<String> attachments,
        String parentNodeId,
        boolean regenerate) {

    public RunInput {
        if (runId == null || runId.isEmpty()) {
            throw new IllegalArgumentException("runId 不能为空");
        }
        message = message == null ? "" : message;
        attachments = attachments == null ? List.of() : List.copyOf(attachments);
    }

    /**
     * 重建新 run 首轮输入的最小状态（无运行时依赖的降级路径）：
     * regenerate 不构造新 human（锚点由树/执行期物化提供）；非空
     * attachments 以 attachment_ids 通道透传；parent_node_id/regenerate
     * 写入 extras 供执行期物化器使用。
     */
    public io.github.paopaonb666.agentbase.core.graph.GraphState toGraphState() {
        java.util.Map<String, Object> extra = new java.util.LinkedHashMap<>();
        if (parentNodeId != null && !parentNodeId.isEmpty()) {
            extra.put("parent_node_id", parentNodeId);
        }
        if (regenerate) {
            extra.put("regenerate", true);
        }
        if (!attachments.isEmpty()) {
            extra.put("attachment_ids", attachments);
        }
        if (regenerate || message.isBlank()) {
            return new io.github.paopaonb666.agentbase.core.graph.GraphState(
                    List.of(), extra);
        }
        return new io.github.paopaonb666.agentbase.core.graph.GraphState(
                List.of(dev.langchain4j.data.message.UserMessage.from(message)), extra);
    }
}
