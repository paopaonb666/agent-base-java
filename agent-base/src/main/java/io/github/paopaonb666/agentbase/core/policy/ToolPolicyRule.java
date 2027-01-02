package io.github.paopaonb666.agentbase.core.policy;

import java.util.Set;

/**
 * 工具策略规则：工具名 glob、参数正则、角色约束；命中即返回 decision。
 * 规则按声明顺序匹配，首个命中生效。
 */
public record ToolPolicyRule(String id, String toolPattern, String argRegex,
                             Set<String> roles, PolicyDecision.Action action, String reason) {

    public ToolPolicyRule {
        id = id == null || id.isBlank() ? "rule" : id;
        toolPattern = toolPattern == null || toolPattern.isBlank() ? "*" : toolPattern;
        argRegex = argRegex == null || argRegex.isBlank() ? null : argRegex;
        roles = roles == null ? Set.of() : Set.copyOf(roles);
        action = action == null ? PolicyDecision.Action.ALLOW : action;
        reason = reason == null ? "" : reason;
    }

    public boolean matches(String toolName, String argsJson, Set<String> callerRoles) {
        if (toolName == null) {
            toolName = "";
        }
        if (!glob(toolPattern, toolName)) {
            return false;
        }
        if (!roles.isEmpty() && (callerRoles == null || callerRoles.stream().noneMatch(roles::contains))) {
            return false;
        }
        return argRegex == null || (argsJson != null && argsJson.matches("(?s).*" + argRegex + ".*"));
    }

    private static boolean glob(String pattern, String value) {
        String regex = pattern.replace(".", "\\.").replace("*", ".*").replace("?", ".");
        return value.matches(regex);
    }
}
