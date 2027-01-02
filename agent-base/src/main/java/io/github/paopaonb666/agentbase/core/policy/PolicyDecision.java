package io.github.paopaonb666.agentbase.core.policy;

/** 工具调用策略判定。 */
public record PolicyDecision(Action action, String ruleId, String reason) {

    public enum Action { ALLOW, DENY, REQUIRE_APPROVAL }

    public static PolicyDecision allow() {
        return new PolicyDecision(Action.ALLOW, "", "allowed");
    }

    public static PolicyDecision deny(String ruleId, String reason) {
        return new PolicyDecision(Action.DENY, ruleId == null ? "" : ruleId,
                reason == null || reason.isBlank() ? "denied by policy" : reason);
    }

    public static PolicyDecision requireApproval(String ruleId, String reason) {
        return new PolicyDecision(Action.REQUIRE_APPROVAL, ruleId == null ? "" : ruleId,
                reason == null || reason.isBlank() ? "approval required" : reason);
    }

    public boolean allowed() {
        return action == Action.ALLOW;
    }
}
