package io.github.paopaonb666.agentbase.core.run;

/** Run 不存在或不属于当前用户（W4 一律映射 404 not_found 掩蔽）。 */
public class RunNotFoundException extends RuntimeException {
    private final String runId;

    public RunNotFoundException(String runId) {
        super("run 不存在: " + runId);
        this.runId = runId;
    }

    public String runId() {
        return runId;
    }
}
