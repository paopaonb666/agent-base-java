package io.github.paopaonb666.agentbase.core.llm;

import dev.langchain4j.exception.AuthenticationException;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.NonRetriableException;
import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.exception.RetriableException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** X4：LLM 错误瞬时性分类回归。 */
class LlmErrorsTest {

    @Test
    void deterministicHttp4xxIsNotTransient() {
        for (int status : new int[]{400, 401, 403, 404, 422}) {
            assertFalse(LlmErrors.isTransient(new HttpException(status, "bad")),
                    "HTTP " + status + " 不应重试");
        }
        assertFalse(LlmErrors.isTransient(new NonRetriableException("bad request")));
        assertFalse(LlmErrors.isTransient(new AuthenticationException("bad key")));
    }

    @Test
    void timeoutRateLimitAnd5xxAreTransient() {
        for (int status : new int[]{408, 429, 500, 502, 503, 504}) {
            assertTrue(LlmErrors.isTransient(new HttpException(status, "retry")),
                    "HTTP " + status + " 应重试");
        }
        assertTrue(LlmErrors.isTransient(new RetriableException("retry")));
        assertTrue(LlmErrors.isTransient(new RateLimitException("429")));
        assertTrue(LlmErrors.isTransient(new IllegalStateException("connection reset")));
    }

    @Test
    void wrappedCauseIsInspected() {
        assertFalse(LlmErrors.isTransient(
                new RuntimeException("wrapper", new HttpException(400, "bad"))));
        assertTrue(LlmErrors.isTransient(
                new RuntimeException("wrapper", new HttpException(503, "down"))));
    }
}
