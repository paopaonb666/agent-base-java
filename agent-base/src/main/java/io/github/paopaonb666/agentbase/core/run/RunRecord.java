package io.github.paopaonb666.agentbase.core.run;

import java.time.Instant;

/**
 * runs 表的不可变行快照（W1，v2 §2 + v3 §1 全列）。
 *
 * <p>时间列由数据库 {@code NOW(6)} 生成（经 {@link RunTx#now()} 读取）；
 * 应用层不信任本地时钟计算租约。{@code RunRecord} 是 W1 冻结的只读模型，
 * W2/W3/W4 通过 {@link RunStore}/{@link RunService} 读写。
 */
public record RunRecord(
        String runId,
        String userId,
        String module,
        String graphModule,
        String threadId,
        RunKind kind,
        String mode,
        String profile,
        RunStatus status,
        int attempt,
        String outcome,
        String leaseOwner,
        long leaseEpoch,
        Instant leaseExpiresAt,
        Instant heartbeatAt,
        String resumeOf,
        String consumedByRunId,
        String turnNodeId,
        Instant cancelRequestedAt,
        String errorCode,
        String errorMessage,
        int promptTokens,
        int completionTokens,
        int llmCalls,
        long lastSeq,
        Instant finalizedAt,
        Instant createdAt,
        Instant startedAt,
        Instant endedAt,
        Instant updatedAt,
        int dispatchSeq,
        int busyRetries,
        Instant queuedAt,
        long eventsPrunedBeforeSeq,
        String finalizerClaimToken,
        Instant finalizerClaimedAt,
        String tenantId,
        String parentRunId,
        String rootRunId,
        String agentId
) {

    public RunRecord {
        if (runId == null || runId.isEmpty()) {
            throw new IllegalArgumentException("runId 不能为空");
        }
        if (status == null) {
            throw new IllegalArgumentException("status 不能为空");
        }
        if (kind == null) {
            kind = RunKind.INVOKE;
        }
        if (mode == null || mode.isEmpty()) {
            mode = "chat";
        }
        if (profile == null || profile.isEmpty()) {
            profile = "main";
        }
        if (tenantId == null || tenantId.isBlank()) {
            tenantId = "default";
        }
        if (parentRunId == null) parentRunId = "";
        if (rootRunId == null) rootRunId = "";
        if (agentId == null) agentId = "";
    }

    public static Builder builder() {
        return new Builder();
    }

    public static Builder builder(RunRecord source) {
        Builder b = new Builder();
        b.runId = source.runId;
        b.userId = source.userId;
        b.module = source.module;
        b.graphModule = source.graphModule;
        b.threadId = source.threadId;
        b.kind = source.kind;
        b.mode = source.mode;
        b.profile = source.profile;
        b.status = source.status;
        b.attempt = source.attempt;
        b.outcome = source.outcome;
        b.leaseOwner = source.leaseOwner;
        b.leaseEpoch = source.leaseEpoch;
        b.leaseExpiresAt = source.leaseExpiresAt;
        b.heartbeatAt = source.heartbeatAt;
        b.resumeOf = source.resumeOf;
        b.consumedByRunId = source.consumedByRunId;
        b.turnNodeId = source.turnNodeId;
        b.cancelRequestedAt = source.cancelRequestedAt;
        b.errorCode = source.errorCode;
        b.errorMessage = source.errorMessage;
        b.promptTokens = source.promptTokens;
        b.completionTokens = source.completionTokens;
        b.llmCalls = source.llmCalls;
        b.lastSeq = source.lastSeq;
        b.finalizedAt = source.finalizedAt;
        b.createdAt = source.createdAt;
        b.startedAt = source.startedAt;
        b.endedAt = source.endedAt;
        b.updatedAt = source.updatedAt;
        b.dispatchSeq = source.dispatchSeq;
        b.busyRetries = source.busyRetries;
        b.queuedAt = source.queuedAt;
        b.eventsPrunedBeforeSeq = source.eventsPrunedBeforeSeq;
        b.finalizerClaimToken = source.finalizerClaimToken;
        b.finalizerClaimedAt = source.finalizerClaimedAt;
        b.tenantId = source.tenantId;
        b.parentRunId = source.parentRunId;
        b.rootRunId = source.rootRunId;
        b.agentId = source.agentId;
        return b;
    }

    /** 可变构造器（仅用于 RunService/测试拼装；不暴露给节点代码）。 */
    public static final class Builder {
        private String runId;
        private String userId;
        private String module;
        private String graphModule;
        private String threadId;
        private RunKind kind;
        private String mode;
        private String profile;
        private RunStatus status;
        private int attempt;
        private String outcome;
        private String leaseOwner;
        private long leaseEpoch;
        private Instant leaseExpiresAt;
        private Instant heartbeatAt;
        private String resumeOf;
        private String consumedByRunId;
        private String turnNodeId;
        private Instant cancelRequestedAt;
        private String errorCode;
        private String errorMessage;
        private int promptTokens;
        private int completionTokens;
        private int llmCalls;
        private long lastSeq;
        private Instant finalizedAt;
        private Instant createdAt;
        private Instant startedAt;
        private Instant endedAt;
        private Instant updatedAt;
        private int dispatchSeq;
        private int busyRetries;
        private Instant queuedAt;
        private long eventsPrunedBeforeSeq;
        private String finalizerClaimToken;
        private Instant finalizerClaimedAt;
        private String tenantId = "default";
        private String parentRunId = "";
        private String rootRunId = "";
        private String agentId = "";

        public Builder runId(String value) { this.runId = value; return this; }
        public Builder userId(String value) { this.userId = value; return this; }
        public Builder module(String value) { this.module = value; return this; }
        public Builder graphModule(String value) { this.graphModule = value; return this; }
        public Builder threadId(String value) { this.threadId = value; return this; }
        public Builder kind(RunKind value) { this.kind = value; return this; }
        public Builder mode(String value) { this.mode = value; return this; }
        public Builder profile(String value) { this.profile = value; return this; }
        public Builder status(RunStatus value) { this.status = value; return this; }
        public Builder attempt(int value) { this.attempt = value; return this; }
        public Builder outcome(String value) { this.outcome = value; return this; }
        public Builder leaseOwner(String value) { this.leaseOwner = value; return this; }
        public Builder leaseEpoch(long value) { this.leaseEpoch = value; return this; }
        public Builder leaseExpiresAt(Instant value) { this.leaseExpiresAt = value; return this; }
        public Builder heartbeatAt(Instant value) { this.heartbeatAt = value; return this; }
        public Builder resumeOf(String value) { this.resumeOf = value; return this; }
        public Builder consumedByRunId(String value) { this.consumedByRunId = value; return this; }
        public Builder turnNodeId(String value) { this.turnNodeId = value; return this; }
        public Builder cancelRequestedAt(Instant value) { this.cancelRequestedAt = value; return this; }
        public Builder errorCode(String value) { this.errorCode = value; return this; }
        public Builder errorMessage(String value) { this.errorMessage = value; return this; }
        public Builder promptTokens(int value) { this.promptTokens = value; return this; }
        public Builder completionTokens(int value) { this.completionTokens = value; return this; }
        public Builder llmCalls(int value) { this.llmCalls = value; return this; }
        public Builder lastSeq(long value) { this.lastSeq = value; return this; }
        public Builder finalizedAt(Instant value) { this.finalizedAt = value; return this; }
        public Builder createdAt(Instant value) { this.createdAt = value; return this; }
        public Builder startedAt(Instant value) { this.startedAt = value; return this; }
        public Builder endedAt(Instant value) { this.endedAt = value; return this; }
        public Builder updatedAt(Instant value) { this.updatedAt = value; return this; }
        public Builder dispatchSeq(int value) { this.dispatchSeq = value; return this; }
        public Builder busyRetries(int value) { this.busyRetries = value; return this; }
        public Builder queuedAt(Instant value) { this.queuedAt = value; return this; }
        public Builder eventsPrunedBeforeSeq(long value) { this.eventsPrunedBeforeSeq = value; return this; }
        public Builder finalizerClaimToken(String value) { this.finalizerClaimToken = value; return this; }
        public Builder finalizerClaimedAt(Instant value) { this.finalizerClaimedAt = value; return this; }
        public Builder tenantId(String value) { this.tenantId = value; return this; }
        public Builder parentRunId(String value) { this.parentRunId = value; return this; }
        public Builder rootRunId(String value) { this.rootRunId = value; return this; }
        public Builder agentId(String value) { this.agentId = value; return this; }

        public RunRecord build() {
            return new RunRecord(runId, userId, module, graphModule, threadId, kind, mode, profile, status, attempt, outcome, leaseOwner, leaseEpoch, leaseExpiresAt, heartbeatAt, resumeOf, consumedByRunId, turnNodeId, cancelRequestedAt, errorCode, errorMessage, promptTokens, completionTokens, llmCalls, lastSeq, finalizedAt, createdAt, startedAt, endedAt, updatedAt, dispatchSeq, busyRetries, queuedAt, eventsPrunedBeforeSeq, finalizerClaimToken, finalizerClaimedAt, tenantId, parentRunId, rootRunId, agentId);
        }
    }
}
