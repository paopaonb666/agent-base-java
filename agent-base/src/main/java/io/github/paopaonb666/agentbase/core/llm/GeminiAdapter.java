package io.github.paopaonb666.agentbase.core.llm;

import java.util.Locale;

/** Google Gemini generateContent 适配器（原始 HTTP 协议转换 + SSE 流式）。 */
public final class GeminiAdapter implements ProviderAdapter {

    @Override
    public String id() {
        return "gemini";
    }

    @Override
    public boolean supports(String provider) {
        if (provider == null) return false;
        String p = provider.trim().toLowerCase(Locale.ROOT);
        return p.equals("gemini") || p.equals("google");
    }

    @Override
    public ModelRuntime build(ProviderRequest req) {
        ProviderHttpModels.GeminiChatModel chat = new ProviderHttpModels.GeminiChatModel(req);
        return new LangChain4jRuntime(chat, new ProviderHttpModels.GeminiStreamingChatModel(req),
                req.model(), req.toolSafeStreaming(), req.contextWindowTokens(),
                req.streamIdleMillis(), req.tokenFactor(), req.usageSink(), req.profile(), req.observer());
    }
}
