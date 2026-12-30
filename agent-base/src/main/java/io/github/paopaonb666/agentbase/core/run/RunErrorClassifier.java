package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.llm.CircuitBreakedModelRuntime;
import io.github.paopaonb666.agentbase.core.llm.LangChain4jRuntime;

/**
 * INTERNAL_ERROR 的分类判定（v2 §3.2，唯一映射点）：熔断 open / 流断
 * （{@link CircuitBreakedModelRuntime.CircuitOpenException} /
 * {@link LangChain4jRuntime.StreamStalledException}，含被包装的 cause 链）
 * → {@code llm_unavailable}（可重试）；其余（含 SQL 写失败、未知
 * RuntimeException、null）→ {@code internal_error}（不可重试）。
 */
public final class RunErrorClassifier {

    private RunErrorClassifier() {
    }

    public static RunErrorCode classify(Throwable error) {
        Throwable current = error;
        int guard = 0;
        while (current != null && guard++ < 32) {
            if (current instanceof CircuitBreakedModelRuntime.CircuitOpenException
                    || current instanceof LangChain4jRuntime.StreamStalledException) {
                return RunErrorCode.LLM_UNAVAILABLE;
            }
            current = current.getCause();
        }
        return RunErrorCode.INTERNAL_ERROR;
    }

    public static boolean retryable(RunErrorCode code) {
        return code == RunErrorCode.LLM_UNAVAILABLE;
    }
}
