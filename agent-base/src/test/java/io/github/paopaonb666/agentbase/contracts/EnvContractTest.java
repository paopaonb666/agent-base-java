package io.github.paopaonb666.agentbase.contracts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.paopaonb666.agentbase.core.config.EnvKeyCatalog;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * env 契约门禁（W0）：{@code .env.example} ↔ {@code contracts/env.contract.json}
 * ↔ {@link EnvKeyCatalog} 三向键集合一致（大小写敏感、保持文件顺序）。
 *
 * <p>键集合口径：{@code .env.example} 中未注释的 {@code ^[A-Z0-9_]+=} 行；
 * {@code # KEY=...} 注释示例不计入。本测试为纯 Java 校验，不依赖 Python；
 * {@code scripts/contracts/gen_env_catalog.py --check} 是给 CI/人工的辅助校验。
 */
class EnvContractTest {

    private static final Pattern KEY_LINE = Pattern.compile("^([A-Z0-9_]+)=(.*)$");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Map<String, String> parseEnvExample(Path file) throws Exception {
        Map<String, String> out = new LinkedHashMap<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            Matcher m = KEY_LINE.matcher(line);
            if (m.matches()) {
                String key = m.group(1);
                assertTrue(out.put(key, m.group(2)) == null, () -> ".env.example 存在重复键：" + key);
            }
        }
        return out;
    }

    private static List<String> contractKeys(JsonNode contract) {
        List<String> keys = new ArrayList<>();
        JsonNode sections = contract.get("sections");
        assertNotNull(sections, "env.contract.json 缺少 sections");
        for (JsonNode section : sections) {
            JsonNode entries = section.get("entries");
            assertNotNull(entries, "env.contract.json section 缺少 entries");
            for (JsonNode entry : entries) {
                keys.add(entry.get("key").asText());
            }
        }
        return keys;
    }

    @Test
    void envExampleContractAndCatalogHaveIdenticalKeySets() throws Exception {
        Path root = ContractsOpenApiCoverageTest.repoRoot();
        Map<String, String> env = parseEnvExample(root.resolve(".env.example"));
        List<String> envKeys = new ArrayList<>(env.keySet());

        JsonNode contract = MAPPER.readTree(
                Files.readString(root.resolve("contracts/env.contract.json"), StandardCharsets.UTF_8));
        assertEquals(envKeys.size(), contract.get("keyCount").asInt(), "env.contract.json keyCount 与 .env.example 不一致");
        List<String> contractKeys = contractKeys(contract);
        assertEquals(envKeys, contractKeys, ".env.example 与 env.contract.json 键集合/顺序不一致");

        List<String> catalogKeys = EnvKeyCatalog.ENTRIES.stream().map(EnvKeyCatalog.Entry::key).toList();
        assertEquals(envKeys, catalogKeys, ".env.example 与 EnvKeyCatalog.ENTRIES 键集合/顺序不一致");
        assertEquals(new LinkedHashSet<>(envKeys), EnvKeyCatalog.KEYS, "EnvKeyCatalog.KEYS 集合不一致");
        assertEquals(envKeys.size(), EnvKeyCatalog.KEYS.size(), "EnvKeyCatalog.KEYS 存在重复键");

        List<String> flattened = new ArrayList<>();
        EnvKeyCatalog.BY_SECTION.values().forEach(flattened::addAll);
        assertEquals(envKeys, flattened, "EnvKeyCatalog.BY_SECTION 分组展开后与 .env.example 不一致");
        assertEquals(EnvKeyCatalog.KEYS.size(),
                EnvKeyCatalog.BY_SECTION.values().stream().mapToInt(List::size).sum(),
                "EnvKeyCatalog.BY_SECTION 分组总数与 KEYS 不一致");

        for (JsonNode section : contract.get("sections")) {
            String sectionName = section.get("name").asText();
            assertTrue(!sectionName.isBlank(), "env.contract.json section name 不能为空");
            for (JsonNode entry : section.get("entries")) {
                String key = entry.get("key").asText();
                assertEquals(env.get(key), entry.get("default").asText(),
                        () -> "env.contract.json default 与 .env.example 不一致：" + key);
                assertTrue(entry.has("note") && entry.get("note").isTextual(),
                        () -> "env.contract.json note 必须是字符串：" + key);
            }
        }

        Set<String> duplicates = new LinkedHashSet<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String key : envKeys) {
            if (!seen.add(key)) {
                duplicates.add(key);
            }
        }
        assertTrue(duplicates.isEmpty(), () -> ".env.example 存在重复键：" + duplicates);
    }
}
