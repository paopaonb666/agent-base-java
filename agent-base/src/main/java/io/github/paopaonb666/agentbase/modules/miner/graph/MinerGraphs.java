package io.github.paopaonb666.agentbase.modules.miner.graph;

import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphBuilder;

import java.util.Set;

/**
 * miner 模块的图构建（ADR-014）：scope → discover → extract → merge → report。
 *
 * <p>线性五节点拓扑：抽取扇出内联在 extract 节点里（有界并发），外层图
 * 恒定 5 个节点步，recursion_limit 不随候选数膨胀。入口路由节点负责
 * {@code /continue} 断点续跑：正常 invoke 从 scope 起跑；续跑（状态带
 * {@code __continue__=true}）按 {@code stage} 回到未完成阶段重放，已完成
 * 的候选由 extract 节点从旁路快照收割跳过。
 */
public final class MinerGraphs {

    private MinerGraphs() {}

    public static CompiledGraph buildMinerGraph(AgentModule.ModuleContext ctx) {
        GraphBuilder.Node route = (state, nodeCtx) -> java.util.Map.of();
        GraphBuilder.Router router = state -> {
            if (!MinerState.continueRun(state)) {
                return "scope";
            }
            return switch (MinerState.stage(state)) {
                case MinerState.STAGE_DISCOVER -> "discover";
                case MinerState.STAGE_EXTRACT -> "extract";
                case MinerState.STAGE_MERGE -> "merge";
                case MinerState.STAGE_REPORT -> "report";
                case MinerState.STAGE_DONE -> GraphBuilder.END;
                default -> "scope";
            };
        };
        return GraphBuilder.begin()
                .addNode("route", route)
                .addNode("scope", MinerScopeNode.make(ctx))
                .addNode("discover", MinerDiscoverNode.make(ctx))
                .addNode("extract", MinerExtractNode.make(ctx))
                .addNode("merge", MinerMergeNode.make(ctx))
                .addNode("report", MinerReportNode.make(ctx))
                .entry("route")
                .addConditionalEdges("route", router,
                        Set.of("scope", "discover", "extract", "merge", "report", GraphBuilder.END))
                .addEdge("scope", "discover")
                .addEdge("discover", "extract")
                .addEdge("extract", "merge")
                .addEdge("merge", "report")
                .addEdge("report", GraphBuilder.END)
                .compile(ctx.checkpointer(), "miner", ctx.toolPool(), null, ctx.redis());
    }
}
