package io.github.paopaonb666.agentbase.core.governance;

import dev.langchain4j.data.message.ChatMessage;
import io.github.paopaonb666.agentbase.core.budget.BudgetReservation;
import io.github.paopaonb666.agentbase.core.context.ContextEngine;
import io.github.paopaonb666.agentbase.core.security.TenantContext;

import java.util.List;
import java.util.UUID;

/** 模型调用预算钩子：调用前预占，成功结算/失败释放。 */
public final class BudgetHooks {

    private BudgetHooks() {}

    public static BudgetReservation reserve(List<ChatMessage> messages, double tokenFactor,
                                            String model) {
        GovernanceRuntime gov = GovernanceRuntime.current();
        int input = ContextEngine.estimateInputTokens(messages, tokenFactor);
        int output = Math.max(0, gov.settings().governance.llmOutputReserveTokens);
        String provider = gov.settings().llm.provider == null ? "deepseek" : gov.settings().llm.provider;
        long estimated = gov.budget().calculator().estimateMicros(provider, model, input, output);
        String callId = "llm_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        try {
            return gov.budget().reserve(TenantContext.current(), "", callId, estimated);
        } catch (io.github.paopaonb666.agentbase.core.budget.BudgetExceededException e) {
            var identity = TenantContext.current();
            try {
                gov.audit().record(identity.tenantId(), identity.userId(), "budget.exceeded",
                        "model", model == null ? "" : model,
                        "{\"estimated_micros\":" + estimated + "}");
            } catch (Exception ignored) {
            }
            throw e;
        }
    }

    /**
     * 预算预检（P0-5）：路由打开 SSE / 产生副作用前，按本轮输入 + 输出预留估算
     * 预占一次并立即释放；ENFORCE 超限直接抛 {@link io.github.paopaonb666.agentbase.core.budget.BudgetExceededException}
     * （HTTP 层映射 429 + code=budget_exceeded），不触发真实 provider 调用。
     * OFF/WARN 策略保持原行为（不拦截）。
     */
    public static void preflight(List<ChatMessage> messages, double tokenFactor, String model) {
        GovernanceRuntime gov = GovernanceRuntime.current();
        if (gov.budget().policy() != io.github.paopaonb666.agentbase.core.budget.BudgetPolicy.ENFORCE) {
            return;
        }
        int input = ContextEngine.estimateInputTokens(messages, tokenFactor);
        int output = Math.max(0, gov.settings().governance.llmOutputReserveTokens);
        String provider = gov.settings().llm.provider == null ? "deepseek" : gov.settings().llm.provider;
        long estimated = gov.budget().calculator().estimateMicros(provider, model, input, output);
        String callId = "pre_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        BudgetReservation reservation;
        try {
            reservation = gov.budget().reserve(TenantContext.current(), "", callId, estimated);
        } catch (io.github.paopaonb666.agentbase.core.budget.BudgetExceededException e) {
            var identity = TenantContext.current();
            try {
                gov.audit().record(identity.tenantId(), identity.userId(), "budget.exceeded",
                        "model", model == null ? "" : model,
                        "{\"estimated_micros\":" + estimated + ",\"stage\":\"preflight\"}");
            } catch (Exception ignored) {
            }
            throw e;
        }
        gov.budget().release(reservation);
    }

    public static void settle(BudgetReservation reservation, int inputTokens,
                              int outputTokens, String model) {
        if (reservation == null) {
            return;
        }
        GovernanceRuntime gov = GovernanceRuntime.current();
        String provider = gov.settings().llm.provider == null ? "deepseek" : gov.settings().llm.provider;
        gov.budget().settle(reservation, inputTokens, outputTokens, provider, model);
    }

    public static void release(BudgetReservation reservation) {
        if (reservation != null) {
            GovernanceRuntime.current().budget().release(reservation);
        }
    }
}
