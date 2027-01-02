package io.github.paopaonb666.agentbase.core.graph;

import java.util.Set;

/**
 * 图执行配置（对应 Python 侧 RunnableConfig.configurable 的受控子集）。
 *
 * <p>W7/W10 扩展 tenantId/parentRunId/rootRunId/agentId/allowedTools/budgetMicros；
 * 旧构造器保持兼容。
 */
public record RunConfig(String threadId, String userId, int recursionLimit, String entryOverride,
                        String tenantId, String parentRunId, String rootRunId, String agentId,
                        Set<String> allowedTools, long budgetMicros) {

    public RunConfig {
        if (threadId == null || threadId.isEmpty()) {
            throw new IllegalArgumentException("RunConfig.threadId 不能为空");
        }
        if (recursionLimit < 1) {
            throw new IllegalArgumentException("RunConfig.recursionLimit 必须 >= 1");
        }
        if (tenantId == null || tenantId.isBlank()) {
            String current = io.github.paopaonb666.agentbase.core.security.TenantContext.current().tenantId();
            tenantId = current == null || current.isBlank() ? "default" : current;
        }
        if (parentRunId == null) parentRunId = "";
        if (rootRunId == null) rootRunId = "";
        if (agentId == null) agentId = "";
        allowedTools = allowedTools == null ? Set.of() : Set.copyOf(allowedTools);
    }

    public RunConfig(String threadId, String userId, int recursionLimit, String entryOverride) {
        this(threadId, userId, recursionLimit, entryOverride, null, "", "", "", Set.of(), 0L);
    }

    public RunConfig(String threadId, String userId, int recursionLimit) {
        this(threadId, userId, recursionLimit, null);
    }

    public static RunConfig of(String threadId, String userId) {
        return new RunConfig(threadId, userId, 25);
    }

    public RunConfig withSubAgent(String parentRunId, String agentId, Set<String> allowedTools,
                                  long budgetMicros) {
        return new RunConfig(threadId, userId, recursionLimit, entryOverride, tenantId,
                parentRunId, parentRunId, agentId, allowedTools, budgetMicros);
    }
}
