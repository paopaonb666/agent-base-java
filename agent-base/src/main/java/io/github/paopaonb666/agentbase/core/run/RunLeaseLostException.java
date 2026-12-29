package io.github.paopaonb666.agentbase.core.run;

/** fencing 失败：租约已易主/过期或 run 已不在 running（I2）。 */
public class RunLeaseLostException extends RuntimeException {
    private final String runId;
    private final String owner;
    private final long epoch;

    public RunLeaseLostException(String runId, String owner, long epoch) {
        super("run 租约已丢失: run=" + runId + ", owner=" + owner + ", epoch=" + epoch);
        this.runId = runId;
        this.owner = owner;
        this.epoch = epoch;
    }

    public String runId() {
        return runId;
    }

    public String owner() {
        return owner;
    }

    public long epoch() {
        return epoch;
    }
}
