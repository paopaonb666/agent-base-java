package io.github.paopaonb666.agentbase.core.collab;

import java.util.Set;

/** 子 Agent 执行作用域：工具白名单通过 ThreadLocal 隔离，不污染父上下文。 */
public final class SubAgentContext {

    private static final ThreadLocal<Set<String>> ALLOWED = new ThreadLocal<>();

    private SubAgentContext() {}

    public static void setAllowedTools(Set<String> allowed) {
        if (allowed == null) {
            ALLOWED.remove();
        } else {
            ALLOWED.set(Set.copyOf(allowed));
        }
    }

    public static Set<String> allowedTools() {
        return ALLOWED.get();
    }

    public static boolean toolAllowed(String toolName) {
        Set<String> allowed = ALLOWED.get();
        return allowed == null || allowed.contains(toolName);
    }

    public static void clear() {
        ALLOWED.remove();
    }
}
