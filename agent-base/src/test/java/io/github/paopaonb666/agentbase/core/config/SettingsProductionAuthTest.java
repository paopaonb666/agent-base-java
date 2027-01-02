package io.github.paopaonb666.agentbase.core.config;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0-5 生产认证配置矩阵：AUTH_MODE 必须可识别；api_key 要求至少一个
 * 非空合法密钥；jwt 要求 HS 密钥或合法 http(s) JWKS URL。
 */
class SettingsProductionAuthTest {

    private static Map<String, String> production(String... overrides) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("ENV", "production");
        env.put("LLM_API_KEY", "sk-test");
        env.put("MEMORY_AUTH_SECRET", "test-memory-secret");
        env.put("RATE_LIMIT_PER_MINUTE", "60");
        env.put("CHECKPOINTER_BACKEND", "memory");
        env.put("AUTH_MODE", "hmac");
        env.put("AUTH_API_KEYS", "");
        env.put("AUTH_JWT_SECRET", "");
        env.put("AUTH_JWT_JWKS_URL", "");
        for (int i = 0; i + 1 < overrides.length; i += 2) {
            env.put(overrides[i], overrides[i + 1]);
        }
        return env;
    }

    private static Settings load(String... overrides) {
        return Settings.load(production(overrides), null);
    }

    private static Settings.SettingsError productionError(String... overrides) {
        Settings settings = load(overrides);
        return assertThrows(Settings.SettingsError.class, settings::ensureProductionReady);
    }

    @Test
    void productionApiKeyModeRequiresUsableKeys() {
        Settings.SettingsError missing = productionError("AUTH_MODE", "api_key");
        assertTrue(missing.getMessage().contains("AUTH_API_KEYS"), missing.getMessage());

        for (String bad : new String[]{
                "{}",
                "[]",
                "not-json",
                "{\"k1\":\"not-an-object\"}",
                "{\" \":{}}",
                "[{\"key\":\"\"}]",
                "[{\"key\":\"  \"}]",
                "[\"k1\"]"
        }) {
            Settings.SettingsError error = productionError(
                    "AUTH_MODE", "api_key", "AUTH_API_KEYS", bad);
            assertTrue(error.getMessage().contains("AUTH_API_KEYS"), bad + " -> " + error.getMessage());
        }

        load("AUTH_MODE", "api_key",
                "AUTH_API_KEYS", "{\"k1\":{\"tenant_id\":\"t1\",\"user_id\":\"u1\",\"roles\":[\"user\"]}}")
                .ensureProductionReady();
        load("AUTH_MODE", "api-key",
                "AUTH_API_KEYS", "[{\"key\":\"k2\",\"tenant_id\":\"t2\",\"user_id\":\"u2\"}]")
                .ensureProductionReady();
        load("AUTH_MODE", "API_KEY",
                "AUTH_API_KEYS", "{\"k3\":{\"user_id\":\"u3\"}}")
                .ensureProductionReady();
    }

    @Test
    void productionJwtModeRequiresSecretOrJwks() {
        Settings.SettingsError missing = productionError("AUTH_MODE", "jwt");
        assertTrue(missing.getMessage().contains("AUTH_JWT_SECRET"), missing.getMessage());
        assertTrue(missing.getMessage().contains("AUTH_JWT_JWKS_URL"), missing.getMessage());

        load("AUTH_MODE", "jwt", "AUTH_JWT_SECRET", "test-jwt-secret").ensureProductionReady();
        load("AUTH_MODE", "jwt",
                "AUTH_JWT_JWKS_URL", "https://issuer.example/.well-known/jwks.json")
                .ensureProductionReady();

        for (String badUrl : new String[]{"ftp://issuer.example/jwks.json", "not-a-url", "https://"}) {
            Settings.SettingsError error = productionError(
                    "AUTH_MODE", "jwt", "AUTH_JWT_JWKS_URL", badUrl);
            assertTrue(error.getMessage().contains("AUTH_JWT_JWKS_URL"),
                    badUrl + " -> " + error.getMessage());
        }
    }

    @Test
    void productionRejectsUnknownAuthMode() {
        Settings.SettingsError error = productionError("AUTH_MODE", "none");
        assertTrue(error.getMessage().contains("AUTH_MODE"), error.getMessage());
    }

    @Test
    void developmentDoesNotEnforceProductionAuthGuards() {
        Settings development = Settings.load(Map.of(
                "ENV", "development",
                "AUTH_MODE", "api_key",
                "AUTH_API_KEYS", ""), null);
        development.ensureProductionReady();
    }
}
