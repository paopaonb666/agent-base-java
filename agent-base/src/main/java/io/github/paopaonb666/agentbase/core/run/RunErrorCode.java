package io.github.paopaonb666.agentbase.core.run;

import java.util.Locale;

/**
 * Run 内部错误码（v2 §3.3，与 API ErrorCode 分离；v3 删除
 * {@code run_busy_retries_exhausted} 统一为 {@code thread_busy}，并新增
 * {@code cursor_node_removed}）。
 */
public enum RunErrorCode {
    MAX_ATTEMPTS,
    LEASE_EXPIRED,
    RUN_FAILED,
    LLM_UNAVAILABLE,
    RECURSION_LIMIT,
    INTERNAL_ERROR,
    THREAD_BUSY,
    INTERRUPTED_EXPIRED,
    ENGINE_DISABLED,
    CURSOR_NODE_REMOVED;

    public String wire() {
        return name().toLowerCase(Locale.ROOT);
    }
}
