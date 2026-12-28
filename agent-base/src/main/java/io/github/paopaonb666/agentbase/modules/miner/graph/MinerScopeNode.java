package io.github.paopaonb666.agentbase.modules.miner.graph;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.graph.GraphBuilder;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * scope 节点（ADR-014 阶段 1）：挖掘目标 → 种子查询规划——对应 Python 侧
 * {@code modules/miner/nodes_scope.py}。
 *
 * <p>结构化调用经 {@link MinerStructured}；解析仍失败时降级为「目标原文
 * 即查询」——规划失败不能让整轮失败。
 */
public final class MinerScopeNode {

    private MinerScopeNode() {}

    public static GraphBuilder.Node make(AgentModule.ModuleContext ctx) {
        int maxQueries = ctx.settings().miner.seedQueryCount;
        return (state, nodeCtx) -> {
            String goal = MinerState.lastHumanText(state.messages());
            if (goal.isEmpty()) {
                goal = "（未提供目标）";
            }
            List<String> queries = new ArrayList<>();
            try {
                String prompt = MinerPrompts.scope(goal, maxQueries);
                JsonNode node = MinerStructured.invoke(ctx, MinerStructured.SEED_PLAN_SCHEMA, prompt);
                queries = MinerStructured.parseSeedPlan(node);
            } catch (Exception e) {
                queries = new ArrayList<>();
            }
            if (queries.isEmpty()) {
                queries = new ArrayList<>();
                queries.add(goal);
            }
            if (queries.size() > maxQueries) {
                queries = new ArrayList<>(queries.subList(0, maxQueries));
            }
            List<Map<String, Object>> tasks = MinerStreaming.displayTasks(
                    List.of(), false, false, false);
            MinerStreaming.emitPlan(nodeCtx, tasks, "created",
                    "规划出 " + queries.size() + " 条种子查询");
            MinerPersist.persistMining(ctx, nodeCtx, tasks, 0);
            Map<String, Object> update = new LinkedHashMap<>();
            update.put(MinerState.GOAL, goal);
            update.put(MinerState.SEED_QUERIES, queries);
            update.put(MinerState.CANDIDATES, List.of());
            update.put(MinerState.RECORDS, List.of());
            update.put(MinerState.ERRORS, List.of());
            update.put(MinerState.STAGE, MinerState.STAGE_DISCOVER);
            update.put(MinerState.CONTINUE_RUN, false);
            return update;
        };
    }
}
