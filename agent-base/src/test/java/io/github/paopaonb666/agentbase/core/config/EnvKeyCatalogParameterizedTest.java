package io.github.paopaonb666.agentbase.core.config;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * W5 env 逐键门禁：对 {@link EnvKeyCatalog#ENTRIES} 每个键使用 catalog 自带的
 * {@code sampleValue}（与默认值不同）调用 {@code Settings.load}，断言配置快照
 * 确实变化；单值枚举键（无合法异值）则断言非法值被 Settings 拒绝且错误信息点名该键。
 * 任何"键在 .env.example 里但 Settings 漏登记"会被静默忽略的问题直接变红。
 */
class EnvKeyCatalogParameterizedTest {

    /** 部分键需要伴随 env 才能通过 Settings 校验（如 provider 非 deepseek 必须显式 base_url）。 */
    private static final Map<String, Map<String, String>> COMPANIONS = Map.of(
            "LLM_PROVIDER", Map.of("LLM_BASE_URL", "http://127.0.0.1:1/v1"),
            "RUN_EXECUTION_MODE", Map.of("RUN_QUEUE_URL", "amqp://guest:guest@127.0.0.1:1/%2F"),
            "MEMORY_WEIGHT_VECTOR", Map.of("MEMORY_WEIGHT_KEYWORD", "0.5"),
            "MEMORY_WEIGHT_KEYWORD", Map.of("MEMORY_WEIGHT_VECTOR", "0.55"),
            "MEMORY_WEIGHT_RECENCY", Map.of("MEMORY_WEIGHT_VECTOR", "0.48"),
            "MEMORY_WEIGHT_SALIENCE", Map.of("MEMORY_WEIGHT_VECTOR", "0.48"));

    private static Map<String, String> envDefaults() throws Exception {
        Path root = repoRoot();
        Map<String, String> out = new LinkedHashMap<>();
        for (String line : Files.readAllLines(root.resolve(".env.example"), StandardCharsets.UTF_8)) {
            int eq = line.indexOf('=');
            if (eq > 0 && line.matches("^[A-Z0-9_]+=.*")) {
                out.put(line.substring(0, eq), line.substring(eq + 1));
            }
        }
        return out;
    }

    private static Path repoRoot() {
        Path p = Path.of("").toAbsolutePath();
        for (int i = 0; i < 6 && p != null; i++) {
            if (Files.isRegularFile(p.resolve(".env.example"))) {
                return p;
            }
            p = p.getParent();
        }
        throw new IllegalStateException("找不到仓库根 .env.example");
    }

    private static Map<String, Object> snapshot(Settings s) {
        try {
            return snapshotObject(s);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, Object> snapshotObject(Object obj) throws ReflectiveOperationException {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Field f : obj.getClass().getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            f.setAccessible(true);
            out.put(f.getName(), snapshotValue(f.get(obj)));
        }
        return out;
    }

    private static Object snapshotValue(Object value) throws ReflectiveOperationException {
        if (value == null || value instanceof String || value instanceof Number
                || value instanceof Boolean || value instanceof Enum<?>) {
            return value;
        }
        if (value instanceof Secret secret) {
            return secret.value();
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(snapshotValue(item));
            }
            return out;
        }
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                out.put(e.getKey(), snapshotValue(e.getValue()));
            }
            return out;
        }
        if (value.getClass().getName().startsWith("io.github.paopaonb666.agentbase.")) {
            return snapshotObject(value);
        }
        return String.valueOf(value);
    }

    /** 宿主环境变量若恰好等于 sampleValue，则换一个不同的数值/布尔值（避免快照无变化误判）。 */
    private static String effectiveSample(EnvKeyCatalog.Entry entry) {
        String sample = entry.sampleValue();
        if (!sample.equals(System.getenv(entry.key()))) {
            return sample;
        }
        if (sample.matches("-?\\d+")) {
            return String.valueOf(Long.parseLong(sample) + 1);
        }
        if (sample.equalsIgnoreCase("true") || sample.equalsIgnoreCase("false")) {
            return sample.equalsIgnoreCase("true") ? "false" : "true";
        }
        return sample + "-alt";
    }

    @Test
    void catalogEntriesCarryNonDefaultSampleValues() throws Exception {
        Map<String, String> defaults = envDefaults();
        for (EnvKeyCatalog.Entry entry : EnvKeyCatalog.ENTRIES) {
            assertFalse(entry.sampleValue() == null || entry.sampleValue().isEmpty(),
                    () -> entry.key() + " 缺少 sampleValue");
            assertNotEquals(defaults.get(entry.key()), entry.sampleValue(),
                    () -> entry.key() + " 的 sampleValue 不能与默认值相同");
        }
        assertEquals(EnvKeyCatalog.ENTRIES.size(), EnvKeyCatalog.KEYS.size());
    }

    @Test
    void everyCatalogKeyIsConsumedBySettingsLoader() throws Exception {
        Map<String, Object> baseline = snapshot(Settings.load(Map.of("ENV", "development"), null));
        List<String> failures = new ArrayList<>();
        for (EnvKeyCatalog.Entry entry : EnvKeyCatalog.ENTRIES) {
            String key = entry.key();
            Map<String, String> env = new LinkedHashMap<>();
            env.put("ENV", "development");
            env.putAll(COMPANIONS.getOrDefault(key, Map.of()));
            env.put(key, effectiveSample(entry));
            if (!entry.consumedBySettings()) {
                Settings ignored = Settings.load(env, null);
                if (!snapshot(ignored).equals(baseline)) {
                    failures.add(key + " 标记为显式忽略但 Settings 快照发生变化");
                }
                continue;
            }
            try {
                Settings loaded = Settings.load(env, null);
                if (snapshot(loaded).equals(baseline)) {
                    failures.add(key + " 被静默忽略（sampleValue=" + entry.sampleValue() + " 未改变快照）");
                }
            } catch (RuntimeException e) {
                // 单值枚举（ENV/LOG_QUEUE_BACKEND/SEARCH_ENGINE_PRIORITY/TASK_QUEUE_BACKEND）
                // 无合法异值：非法 sampleValue 被拒绝且错误信息点名该键，同样证明键被消费。
                String msg = String.valueOf(e.getMessage());
                if (!msg.contains(key)) {
                    failures.add(key + " 抛出的错误未点名该键：" + e.getClass().getSimpleName() + ": " + msg);
                }
            }
        }
        assertTrue(failures.isEmpty(),
                () -> "以下 env 键未被 Settings.load 正确消费：\n" + String.join("\n", failures));
    }
}
