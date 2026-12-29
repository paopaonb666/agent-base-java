package io.github.paopaonb666.agentbase.core.llm;

import dev.langchain4j.model.output.TokenUsage;
import io.github.paopaonb666.agentbase.extensions.Metrics;

import java.util.function.BiConsumer;

/**
 * usage 回调（usageSink）的现成实现，对应 Python core/llm.py 挂在模型上的
 * {@code LlmUsageMeter}：把每次调用结束的 {@code (model, TokenUsage)} 转投
 * LLM 用量观测计数器（{@link Metrics#llm()}）。
 *
 * <p>组合根无条件把 {@link #llmMetricsSink} 传给 {@link LlmFactory#buildLlm}
 * 与 {@link LlmFactory#buildFallbacks}——只记不限，观测尽力而为。
 */
public final class UsageSinks {

    private UsageSinks() {
    }

    /**
     * LLM 用量观测 sink：投递给 {@link Metrics#llm()} 的
     * {@code observe(profile, input, output)}。
     *
     * <p>{@code usage == null}（provider 未回报 usage）时按 (0,0) 记账——
     * 调用次数仍 +1，token 不建键（对应 Python LlmUsageMeter 的
     * {@code observe(profile, 0, 0)}）；input/output 为 null 按 0 计。
     * profile 在构造期校验（非法值直接抛 {@link IllegalArgumentException}，
     * 与 Python {@code LlmUsageMeter.__init__} 的 ValueError 对齐）。
     *
     * @param profile 档位标签（"main" 或 "fast"），进指标维度
     */
    public static BiConsumer<String, TokenUsage> llmMetricsSink(String profile) {
        String safeProfile = profile == null ? "main" : profile;
        if (!Metrics.LLM_PROFILES.contains(safeProfile)) {
            throw new IllegalArgumentException(
                    "unknown llm profile '%s'; expected %s".formatted(safeProfile, Metrics.LLM_PROFILES));
        }
        return (model, usage) -> {
            long input = 0;
            long output = 0;
            if (usage != null) {
                input = usage.inputTokenCount() == null ? 0 : usage.inputTokenCount();
                output = usage.outputTokenCount() == null ? 0 : usage.outputTokenCount();
            }
            Metrics.llm().observe(safeProfile, input, output);
        };
    }
}
