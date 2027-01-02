package io.github.paopaonb666.agentbase.core.llm;

import io.github.paopaonb666.agentbase.core.config.Settings;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Provider 适配器注册表：内置 OpenAI 兼容；可注册自定义 provider。 */
public final class ProviderRegistry {

    private static final Map<String, ProviderAdapter> ADAPTERS = new LinkedHashMap<>();

    static {
        register(new OpenAiCompatibleAdapter());
        register(new AnthropicAdapter());
        register(new GeminiAdapter());
    }

    private ProviderRegistry() {}

    public static synchronized void register(ProviderAdapter adapter) {
        if (adapter != null) {
            ADAPTERS.put(adapter.id().toLowerCase(Locale.ROOT), adapter);
        }
    }

    public static synchronized ProviderAdapter resolve(String provider) {
        String p = provider == null ? "deepseek" : provider.trim().toLowerCase(Locale.ROOT);
        for (ProviderAdapter adapter : ADAPTERS.values()) {
            if (adapter.supports(p)) {
                return adapter;
            }
        }
        throw new Settings.SettingsError("unknown LLM_PROVIDER '%s'; registered adapters: %s"
                .formatted(provider, String.join(", ", ADAPTERS.keySet())));
    }

    public static synchronized List<String> registered() {
        return List.copyOf(ADAPTERS.keySet());
    }
}
