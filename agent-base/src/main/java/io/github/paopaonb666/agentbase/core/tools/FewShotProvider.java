package io.github.paopaonb666.agentbase.core.tools;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 工具 few-shot 示例提供器：从 JSON 文件加载 [{tool, query, args}] 并按词面相似度选 top-N。 */
public final class FewShotProvider {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    public record Example(String tool, String query, String args) {}

    private final List<Example> examples;

    public FewShotProvider(List<Example> examples) {
        this.examples = examples == null ? List.of() : List.copyOf(examples);
    }

    public static FewShotProvider fromFile(String path) {
        if (path == null || path.isBlank()) {
            return new FewShotProvider(List.of());
        }
        try {
            String json = Files.readString(Path.of(path));
            List<Example> list = MAPPER.readValue(json, new TypeReference<List<Example>>() {});
            return new FewShotProvider(list);
        } catch (Exception e) {
            throw new IllegalArgumentException("TOOL_FEWSHOT_PATH 读取失败: " + e.getMessage(), e);
        }
    }

    public List<Example> select(String query, String toolName, int topN, double minScore) {
        if (examples.isEmpty() || topN <= 0) {
            return List.of();
        }
        Set<String> q = terms((query == null ? "" : query) + " " + (toolName == null ? "" : toolName));
        List<Scored> scored = new ArrayList<>();
        for (Example e : examples) {
            if (toolName != null && !toolName.isBlank() && !e.tool().equals(toolName)) {
                continue;
            }
            Set<String> et = terms(e.tool() + " " + e.query());
            long overlap = q.stream().filter(et::contains).count();
            double score = q.isEmpty() ? 0 : overlap / (double) q.size();
            if (score >= minScore) {
                scored.add(new Scored(e, score));
            }
        }
        scored.sort((a, b) -> Double.compare(b.score(), a.score()));
        List<Example> out = new ArrayList<>();
        for (Scored s : scored) {
            if (out.size() >= topN) break;
            out.add(s.example());
        }
        return out;
    }

    private record Scored(Example example, double score) {}

    private static Set<String> terms(String text) {
        Set<String> out = new LinkedHashSet<>();
        for (String t : text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}_-]+")) {
            if (t.length() >= 2) out.add(t);
        }
        return out;
    }
}
