package io.github.paopaonb666.agentbase.core.llm;

import java.util.Locale;

/** Anthropic Messages API 适配器（无额外 SDK 依赖，原始 HTTP 协议转换 + SSE 流式）。 */
public final class AnthropicAdapter implements ProviderAdapter {

    @Override
    public String id() {
        return "anthropic";
    }

    @Override
    public boolean supports(String provider) {
        if (provider == null) return false;
        String p = provider.trim().toLowerCase(Locale.ROOT);
        return p.equals("anthropic") || p.equals("claude");
    }

    @Override
    public ModelRuntime build(ProviderRequest req) {
        ProviderHttpModels.AnthropicChatModel chat = new ProviderHttpModels.AnthropicChatModel(req);
        return new LangChain4jRuntime(chat, new ProviderHttpModels.AnthropicStreamingChatModel(req),
                req.model(), req.toolSafeStreaming(), req.contextWindowTokens(),
                req.streamIdleMillis(), req.tokenFactor(), req.usageSink(), req.profile(), req.observer());
    }
}
