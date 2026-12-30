package io.github.paopaonb666.agentbase.core.run;

import java.time.Instant;

/** 一次成功 claim 的租约凭据（I2 fencing：写路径必须携带 owner + epoch）。 */
public record RunLease(String runId, String owner, long epoch, int attempt, Instant expiresAt) {

    public RunLease {
        if (runId == null || runId.isEmpty()) {
            throw new IllegalArgumentException("runId 不能为空");
        }
        if (owner == null || owner.isEmpty()) {
            throw new IllegalArgumentException("lease owner 不能为空");
        }
        if (epoch < 1) {
            throw new IllegalArgumentException("lease epoch 必须 >= 1");
        }
        if (attempt < 1) {
            throw new IllegalArgumentException("lease attempt 必须 >= 1");
        }
    }
}
