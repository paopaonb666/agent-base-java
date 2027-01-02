package io.github.paopaonb666.agentbase.core.tools;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Optional;

/** 工具参数确定性修复：去 markdown 围栏、尾逗号、单引号包裹等。 */
public final class ArgRepairer {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TRAILING_COMMA = ",\\s*([}\\]])";

    private ArgRepairer() {}

    public static Optional<String> repair(String argsJson) {
        if (argsJson == null || argsJson.isBlank()) {
            return Optional.of("{}");
        }
        String text = argsJson.strip();
        if (text.startsWith("\u0060\u0060\u0060")) {
            int firstNl = text.indexOf('\n');
            int lastFence = text.lastIndexOf("\u0060\u0060\u0060");
            if (firstNl > 0 && lastFence > firstNl) {
                text = text.substring(firstNl + 1, lastFence).strip();
            }
        }
        String[] candidates = {
                text,
                text.replaceAll(TRAILING_COMMA, "$1"),
                text.replace('\'', '"'),
                text.replaceAll(TRAILING_COMMA, "$1").replace('\'', '"')
        };
        for (String candidate : candidates) {
            try {
                MAPPER.readTree(candidate);
                return Optional.of(candidate);
            } catch (Exception ignored) {
            }
        }
        return Optional.empty();
    }
}
