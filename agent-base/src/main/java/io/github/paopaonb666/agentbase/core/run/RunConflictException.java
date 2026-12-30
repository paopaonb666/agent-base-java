package io.github.paopaonb666.agentbase.core.run;

/**
 * 状态/线程冲突（W4 映射 409 run_conflict）：I1 线程独占命中、状态不允许
 * 或 resume 竞争失败。{@code reason} 供测试与映射层区分具体原因。
 */
public class RunConflictException extends RuntimeException {

    private final String reason;
    private final String blockingRunId;
    private final RunStatus blockingStatus;

    public RunConflictException(String reason, String message) {
        this(reason, message, null, null);
    }

    public RunConflictException(String reason, String message,
                                String blockingRunId, RunStatus blockingStatus) {
        super(message);
        this.reason = reason;
        this.blockingRunId = blockingRunId;
        this.blockingStatus = blockingStatus;
    }

    public String reason() {
        return reason;
    }

    public String blockingRunId() {
        return blockingRunId;
    }

    public RunStatus blockingStatus() {
        return blockingStatus;
    }
}
