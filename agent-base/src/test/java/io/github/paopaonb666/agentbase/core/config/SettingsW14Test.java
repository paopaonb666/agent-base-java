package io.github.paopaonb666.agentbase.core.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W1.4 配置缺陷猎捕回归（F4/F5/F6/F7/F9/F10/X5）。 */
class SettingsW14Test {

    @TempDir
    Path tempDir;

    @Test
    void nonFiniteFloatIsRejected() {
        for (String bad : new String[]{"Infinity", "-Infinity", "NaN"}) {
            Settings.SettingsError error = assertThrows(Settings.SettingsError.class,
                    () -> Settings.load(Map.of(
                            "ENV", "development",
                            "LLM_REQUEST_TIMEOUT_SECONDS", bad), null),
                    "timeout=" + bad);
            assertTrue(error.getMessage().contains("finite"), error.getMessage());
        }
    }

    @Test
    void defaultCheckpointerBackendIsMysql() {
        Settings s = Settings.load(Map.of("ENV", "development"), null);
        assertEquals("mysql", s.checkpointer.backend);
    }

    @Test
    void sqliteBackendIsRejectedWithMigrationHint() {
        Settings.SettingsError error = assertThrows(Settings.SettingsError.class,
                () -> Settings.load(Map.of(
                        "ENV", "development",
                        "CHECKPOINTER_BACKEND", "sqlite"), null));
        assertTrue(error.getMessage().contains("removed in ADR-016"), error.getMessage());
        assertTrue(error.getMessage().contains("CHECKPOINTER_BACKEND=mysql"), error.getMessage());
        assertTrue(error.getMessage().contains("not migrated"), error.getMessage());
    }

    @Test
    void agentModulesMustBeNonEmptyAndUnique() {
        Settings.SettingsError empty = assertThrows(Settings.SettingsError.class,
                () -> Settings.load(Map.of(
                        "ENV", "development",
                        "AGENT_MODULES", ""), null));
        assertTrue(empty.getMessage().contains("AGENT_MODULES"), empty.getMessage());

        Settings.SettingsError duplicate = assertThrows(Settings.SettingsError.class,
                () -> Settings.load(Map.of(
                        "ENV", "development",
                        "AGENT_MODULES", "chat,planner,chat"), null));
        assertTrue(duplicate.getMessage().contains("duplicates"), duplicate.getMessage());
        assertTrue(duplicate.getMessage().contains("chat"), duplicate.getMessage());
    }

    @Test
    void dottedSectionKeyIsLiftedToSection() {
        Settings s = Settings.load(Map.of(
                "ENV", "development",
                "memory.enabled", "false"), null);
        assertFalse(s.memory.enabled);
        Settings upper = Settings.load(Map.of(
                "ENV", "development",
                "MEMORY.ENABLED", "false"), null);
        assertFalse(upper.memory.enabled);
    }

    @Test
    void nonDeepseekProviderRequiresExplicitBaseUrl() {
        Settings.SettingsError error = assertThrows(Settings.SettingsError.class,
                () -> Settings.load(Map.of(
                        "ENV", "development",
                        "LLM_PROVIDER", "openai-compatible"), null));
        assertTrue(error.getMessage().contains("LLM_BASE_URL"), error.getMessage());

        Settings ok = Settings.load(Map.of(
                "ENV", "development",
                "LLM_PROVIDER", "openai-compatible",
                "LLM_BASE_URL", "https://api.openai.com/v1"), null);
        assertEquals("openai-compatible", ok.llm.provider);
        assertEquals("https://api.openai.com/v1", ok.llm.baseUrl);
    }

    @Test
    void emptyDotenvValuesAreTreatedAsUnset() throws Exception {
        Path env = tempDir.resolve(".env");
        Files.writeString(env, "LLM_MODEL=from-dotenv\nLLM_API_KEY=\nENV=\n",
                StandardCharsets.UTF_8);
        Settings s = Settings.load(Map.of("ENV", "development"), env);
        assertEquals("from-dotenv", s.llm.model);
        assertEquals("development", s.env, "空 ENV 不覆盖显式值");
        assertEquals("", s.llm.apiKey.value(), "空 API key 按未设置处理");
    }

    @Test
    void requestTimeoutDefaultsAndLegacyAlias() {
        Settings defaults = Settings.load(Map.of("ENV", "development"), null);
        assertEquals(300.0, defaults.llm.mainTimeoutSeconds, 1e-9);

        Settings tuned = Settings.load(Map.of(
                "ENV", "development",
                "LLM_REQUEST_TIMEOUT_SECONDS", "120"), null);
        assertEquals(120.0, tuned.llm.mainTimeoutSeconds, 1e-9);

        Settings legacy = Settings.load(Map.of(
                "ENV", "development",
                "LLM_MAIN_TIMEOUT", "90"), null);
        assertEquals(90.0, legacy.llm.mainTimeoutSeconds, 1e-9);

        assertThrows(Settings.SettingsError.class, () -> Settings.load(Map.of(
                "ENV", "development",
                "LLM_REQUEST_TIMEOUT_SECONDS", "0"), null));
    }
}
