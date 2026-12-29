package io.github.paopaonb666.agentbase.core.run;

/** claim 成功结果：claim 后的 run 快照 + 租约凭据。 */
public record RunClaim(RunRecord run, RunLease lease) {
}
