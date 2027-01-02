package io.github.paopaonb666.agentbase.core.llm;

import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;

import java.util.Locale;
import java.util.Set;

/** OpenAI 兼容协议适配器（DeepSeek/Zhipu/OpenAI/Moonshot/Qwen 等）。 */
public final class OpenAiCompatibleAdapter implements ProviderAdapter {

    private static final Set<String> IDS = Set.of(
            "deepseek", "zhipu", "openai", "openai-compatible", "openai_compatible",
            "moonshot", "qwen", "siliconflow");

    @Override
    public String id() {
        return "openai-compatible";
    }

    @Override
    public boolean supports(String provider) {
        return provider != null && IDS.contains(provider.trim().toLowerCase(Locale.ROOT));
    }

    @Override
    public ModelRuntime build(ProviderRequest req) {
        OpenAiChatModel chat = OpenAiChatModel.builder()
                .baseUrl(req.baseUrl())
                .apiKey(req.apiKey())
                .modelName(req.model())
                .timeout(req.timeout())
                .maxRetries(0)
                .build();
        OpenAiStreamingChatModel streaming = OpenAiStreamingChatModel.builder()
                .baseUrl(req.baseUrl())
                .apiKey(req.apiKey())
                .modelName(req.model())
                .timeout(req.timeout())
                .build();
        return new LangChain4jRuntime(chat, streaming, req.model(), req.toolSafeStreaming(),
                req.contextWindowTokens(), req.streamIdleMillis(), req.tokenFactor(),
                req.usageSink(), req.profile(), req.observer());
    }
}
