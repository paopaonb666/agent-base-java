package io.github.paopaonb666.agentbase.core.policy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 工具策略引擎：TOOL_POLICY_MODE=off 时全放行；无规则=全放行。 */
public final class ToolPolicyEngine {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final boolean enabled;
    private final List<ToolPolicyRule> rules;

    public ToolPolicyEngine(boolean enabled, List<ToolPolicyRule> rules) {
        this.enabled = enabled;
        this.rules = rules == null ? List.of() : List.copyOf(rules);
    }

    public static ToolPolicyEngine disabled() {
        return new ToolPolicyEngine(false, List.of());
    }

    public static ToolPolicyEngine fromJson(String mode, String json) {
        boolean on = mode == null || mode.isBlank() || !"off".equalsIgnoreCase(mode.trim());
        return new ToolPolicyEngine(on, parseRules(json));
    }

    public static List<ToolPolicyRule> parseRules(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = MAPPER.readTree(json);
            List<ToolPolicyRule> out = new ArrayList<>();
            if (root.isArray()) {
                for (JsonNode n : root) {
                    out.add(parseRule(n));
                }
            } else if (root.isObject()) {
                out.add(parseRule(root));
            }
            return out;
        } catch (Exception e) {
            throw new IllegalArgumentException("TOOL_POLICY_RULES_JSON 非法: " + e.getMessage(), e);
        }
    }

    private static ToolPolicyRule parseRule(JsonNode n) {
        Set<String> roles = new LinkedHashSet<>();
        if (n.has("roles") && n.get("roles").isArray()) {
            for (JsonNode r : n.get("roles")) {
                roles.add(r.asText());
            }
        }
        String action = n.path("action").asText("ALLOW").trim().toUpperCase();
        return new ToolPolicyRule(
                n.path("id").asText("rule"),
                n.path("tool").asText(n.path("tool_pattern").asText("*")),
                n.hasNonNull("arg_regex") ? n.get("arg_regex").asText() : null,
                roles,
                PolicyDecision.Action.valueOf(action),
                n.path("reason").asText(""));
    }

    public boolean enabled() {
        return enabled;
    }

    public List<ToolPolicyRule> rules() {
        return rules;
    }

    public PolicyDecision evaluate(io.github.paopaonb666.agentbase.core.security.Identity identity,
                                   String toolName, String argsJson, ToolRisk risk) {
        if (!enabled || rules.isEmpty()) {
            return PolicyDecision.allow();
        }
        Set<String> callerRoles = identity == null ? Set.of() : identity.roles();
        for (ToolPolicyRule rule : rules) {
            if (rule.matches(toolName, argsJson, callerRoles)) {
                return new PolicyDecision(rule.action(), rule.id(), rule.reason());
            }
        }
        return PolicyDecision.allow();
    }
}
