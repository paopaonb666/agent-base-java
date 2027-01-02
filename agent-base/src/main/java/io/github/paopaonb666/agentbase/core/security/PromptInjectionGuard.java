package io.github.paopaonb666.agentbase.core.security;

import io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 外部工具结果提示注入护栏：MARK/SANITIZE/STRICT 包装，BLOCK 直接拦截并审计。 */
public final class PromptInjectionGuard {

    private static final Logger LOG = LoggerFactory.getLogger(PromptInjectionGuard.class);
    public static final String BLOCKED_PREFIX =
            "[BLOCKED_UNTRUSTED_TOOL_OUTPUT: 检测到疑似提示注入，内容已拦截]";

    private PromptInjectionGuard() {}

    /** 应用信任策略并返回最终上下文文本；BLOCK 模式下命中注入特征时替换为拦截文本。 */
    public static String guard(String toolName, String output, boolean external) {
        return guard(toolName, output, external, false);
    }

    public static String guard(String toolName, String output, boolean external, boolean isMcpTool) {
        if (output == null || output.isEmpty() || !external) {
            return output;
        }
        ContentTrustPolicy policy = GovernanceRuntime.current().trust();
        boolean suspicious = policy.suspicious(output);
        if (suspicious) {
            LOG.warn("prompt-injection-guard: 外部工具 {} 输出命中注入特征（mode={}）",
                    toolName, policy.mode());
            try {
                GovernanceRuntime.current().audit().record(
                        TenantContext.current().tenantId(), TenantContext.current().userId(),
                        "prompt_injection.detected", "tool", toolName == null ? "" : toolName,
                        "{\"mode\":\"" + policy.mode() + "\"}");
            } catch (Exception ignored) {
            }
            if (policy.mode() == ContentTrustPolicy.Mode.BLOCK) {
                return BLOCKED_PREFIX;
            }
        }
        if (policy.mode() == ContentTrustPolicy.Mode.MARK) {
            return io.github.paopaonb666.agentbase.core.context.ContextEngine
                    .wrapUntrusted(toolName, output, isMcpTool);
        }
        return policy.wrap(toolName, output, true);
    }
}
