package io.github.paopaonb666.agentbase.core.text;

/** tokenizer 选择：auto/jtokkit 用真实 tokenizer，estimate 用字符系数估算。 */
public final class TokenCounterFactory {

    private TokenCounterFactory() {}

    public static TokenCounter fromSetting(String mode) {
        String m = mode == null ? "auto" : mode.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (m) {
            case "estimate", "estimating" -> EstimatingTokenCounter.INSTANCE;
            case "auto", "jtokkit", "" -> JTokkitTokenCounter.CL100K;
            default -> throw new IllegalArgumentException("LLM_TOKENIZER 必须是 auto|jtokkit|estimate，got: " + mode);
        };
    }
}
