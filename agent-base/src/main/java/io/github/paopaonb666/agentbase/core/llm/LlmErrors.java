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

    /**
     * 取消/中断不是 provider 故障：SSE 客户端断连后生产者线程被中断，
     * LangChain4jRuntime 的等待循环把 InterruptedException 包成
     * IllegalStateException；它不得触发重试/fallback（会额外发真实 LLM
     * 调用并延迟线程释放）。
     */
    static boolean isCancellation(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof InterruptedException
                    || current instanceof java.util.concurrent.CancellationException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
