package io.github.paopaonb666.agentbase.core.collab;

import java.util.Set;

/** 子 Agent 隔离规格：模块、允许工具、轮数/超时/预算边界。 */
public record SubAgentSpec(String module, Set<String> allowedTools, int maxTurns,
                           double timeoutSeconds, long budgetMicros) {
    public SubAgentSpec {
        module = module == null || module.isBlank() ? "chat" : module;
        allowedTools = allowedTools == null ? null : Set.copyOf(allowedTools);
        maxTurns = maxTurns <= 0 ? 8 : maxTurns;
        timeoutSeconds = timeoutSeconds <= 0 ? 120 : timeoutSeconds;
        budgetMicros = Math.max(0, budgetMicros);
    }
}
