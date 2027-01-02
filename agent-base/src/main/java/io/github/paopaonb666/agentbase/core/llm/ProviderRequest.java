package io.github.paopaonb666.agentbase.core.llm;

import dev.langchain4j.model.output.TokenUsage;

import java.time.Duration;
import java.util.function.BiConsumer;

public record ProviderRequest(String provider, String baseUrl, String apiKey, String model,
                              Duration timeout, boolean toolSafeStreaming,
                              int contextWindowTokens, long streamIdleMillis,
                              double tokenFactor, BiConsumer<String, TokenUsage> usageSink,
                              String profile, LlmCallObserver observer) {
}
