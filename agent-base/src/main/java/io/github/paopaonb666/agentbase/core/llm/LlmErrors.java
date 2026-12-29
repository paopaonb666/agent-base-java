package io.github.paopaonb666.agentbase.core.llm;

import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.NonRetriableException;
import dev.langchain4j.exception.RetriableException;

/**
 * LLM 调用错误分类（账本 X4）：确定性 4xx（除 408/429）不重试，其余
 * 连接类/5xx/限流/超时按瞬时处理。对应 Python {@code _is_transient_llm_error}。
 */
final class LlmErrors {

    private LlmErrors() {
    }

    static boolean isTransient(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof HttpException http) {
                int status = http.statusCode();
                return status == 408 || status == 429 || status >= 500;
            }
            if (current instanceof NonRetriableException) {
                return false;
            }
            if (current instanceof RetriableException) {
                return true;
            }
            current = current.getCause();
        }
        return true;
    }
}
