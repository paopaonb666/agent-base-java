package io.github.paopaonb666.agentbase.memory.pipeline;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 记忆抽取结构化执行器：JSON 校验 + 有限重试 + heuristic/none 降级。
 * 不改变 MemoryPipeline 现有 extractCandidates 的异常契约，供 capture 管线按配置启用。
 */
public final class StructuredExtractor {

    private StructuredExtractor() {}

    public static List<MemoryPipeline.Candidate> parse(String raw) {
        Object parsed = MemoryPipeline.parseJsonBlock(raw);
        if (!(parsed instanceof List<?> list)) {
            throw new IllegalArgumentException("抽取输出不是 JSON 数组");
        }
        List<MemoryPipeline.Candidate> out = new ArrayList<>();
        for (Object item : list.subList(0, Math.min(list.size(), 5))) {
            if (!(item instanceof Map<?, ?> rawMap)) {
                continue;
            }
            Object contentRaw = rawMap.get("content");
            String content = contentRaw == null ? "" : String.valueOf(contentRaw).strip();
            if (content.isEmpty() || "null".equals(content)) {
                continue;
            }
            Object kindRaw = rawMap.get("kind");
            String kind = kindRaw == null ? "semantic" : String.valueOf(kindRaw);
            if (!io.github.paopaonb666.agentbase.memory.store.Models.KNOWN_MEMORY_KINDS.contains(kind)) {
                kind = "semantic";
            }
            double salience;
            try {
                Object salRaw = rawMap.get("salience");
                salience = Double.parseDouble(salRaw == null ? "0.5" : String.valueOf(salRaw));
            } catch (NumberFormatException e) {
                salience = 0.5;
            }
            if (Double.isNaN(salience)) {
                salience = 0.5;
            }
            salience = Math.min(Math.max(salience, 0.0), 1.0);
            List<String> tags = new ArrayList<>();
            if (rawMap.get("tags") instanceof List<?> rawTags) {
                for (Object tag : rawTags) {
                    if (tags.size() >= 10) break;
                    tags.add(String.valueOf(tag));
                }
            }
            out.add(new MemoryPipeline.Candidate(content, kind, salience, tags));
        }
        return out;
    }

    public static List<MemoryPipeline.Candidate> extract(String transcript, Supplier<String> llm,
                                                          int maxAttempts, String fallbackMode) {
        int attempts = Math.max(1, maxAttempts);
        RuntimeException last = null;
        for (int i = 0; i < attempts; i++) {
            try {
                String raw = llm.get();
                return parse(raw);
            } catch (IllegalArgumentException e) {
                last = e;
            }
        }
        if ("heuristic".equalsIgnoreCase(fallbackMode)) {
            return heuristic(transcript);
        }
        if (last != null) {
            throw last;
        }
        return List.of();
    }

    static List<MemoryPipeline.Candidate> heuristic(String transcript) {
        if (transcript == null || transcript.isBlank()) {
            return List.of();
        }
        String text = transcript.strip();
        int nl = text.indexOf('\n');
        String line = (nl > 0 ? text.substring(0, nl) : text).strip();
        if (line.length() > 200) {
            line = line.substring(0, 200);
        }
        if (line.isEmpty()) {
            return List.of();
        }
        return List.of(new MemoryPipeline.Candidate(line, "semantic", 0.4, List.of("fallback")));
    }
}
