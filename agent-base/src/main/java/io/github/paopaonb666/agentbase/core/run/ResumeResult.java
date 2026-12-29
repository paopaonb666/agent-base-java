package io.github.paopaonb666.agentbase.core.run;

/**
 * resume 结果：{@code source} 是操作前的源 run（paused 源会变为 resumed；
 * interrupted 源自身重排），{@code run} 是当前活动 run（paused 时为新 run，
 * interrupted 时为同一 run），{@code createdNewRun} 区分两种分支。
 */
public record ResumeResult(RunRecord source, RunRecord run, boolean createdNewRun) {
}
