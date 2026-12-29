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

    /** 重建新 run 首轮输入（消息为空时返回空状态，由游标判定表处理）。 */
    public io.github.paopaonb666.agentbase.core.graph.GraphState toGraphState() {
        if (message.isBlank()) {
            return new io.github.paopaonb666.agentbase.core.graph.GraphState();
        }
        return new io.github.paopaonb666.agentbase.core.graph.GraphState(
                List.of(dev.langchain4j.data.message.UserMessage.from(message)),
                java.util.Map.of());
    }
}
