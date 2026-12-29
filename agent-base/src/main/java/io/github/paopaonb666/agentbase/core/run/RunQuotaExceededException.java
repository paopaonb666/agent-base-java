package io.github.paopaonb666.agentbase.core.run;

/** 配额超限（W4 映射 429 rate_limited）：用户 occupying run 上限或 steer 队列满。 */
public class RunQuotaExceededException extends RuntimeException {

    private final String reason;
    private final long current;
    private final long limit;

    public RunQuotaExceededException(String reason, String message, long current, long limit) {
        super(message);
        this.reason = reason;
        this.current = current;
        this.limit = limit;
    }

    public String reason() {
        return reason;
    }

    public long current() {
        return current;
    }

    public long limit() {
        return limit;
    }
}
