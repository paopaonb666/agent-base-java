package io.github.paopaonb666.agentbase.core.llm;

/**
 * 一次实际 provider 尝试的计量终态（W5 v2 §7.1）：成功与失败候选都产出一条，
 * {@code durationMs} 为真实墙钟耗时（流式从发起到流结束/中断），
 * {@code ok=false} 时 tokens 记 0 与「成功但 provider 未回 usage（tokens=0）」
 * 严格区分。
 */
public record LlmCallEnd(
        String model,
        String profile,
        int promptTokens,
        int completionTokens,
        long durationMs,
        boolean ok,
        int fallbackIndex,
        String errorKind) {

    public LlmCallEnd {
        model = model == null ? "" : model;
        profile = profile == null || profile.isBlank() ? "main" : profile;
        promptTokens = Math.max(0, promptTokens);
        completionTokens = Math.max(0, completionTokens);
        durationMs = Math.max(0L, durationMs);
        fallbackIndex = Math.max(0, fallbackIndex);
    }
}
