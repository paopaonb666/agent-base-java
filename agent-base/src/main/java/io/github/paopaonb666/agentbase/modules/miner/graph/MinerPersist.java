package io.github.paopaonb666.agentbase.modules.miner.graph;

import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.ThreadId;
import io.github.paopaonb666.agentbase.core.graph.NodeContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 挖掘进度的旁路持久化（ADR-014）——对应 Python 侧
 * {@code modules/miner/persist.py}。
 *
 * <p>miner 图在每个状态变更点把展示任务表 upsert 进 {@code plan_snapshots}
 * 表，plan 检查端点读表而非图状态。旁路语义：写失败只记日志，绝不影响图
 * 执行；{@code planStore} 缺席时退化为只写图状态。候选任务行带
 * {@code candidate_id} 与 {@code record} 两个非契约字段（SSE 侧 emitPlan
 * 按契约剥离），extract 节点入口按它们收割，{@code /continue} 重放跳过
 * 已完成候选。
 */
public final class MinerPersist {

    private static final Logger LOG = LoggerFactory.getLogger(MinerPersist.class);

    private MinerPersist() {}

    /** 把当前进度快照落表（旁路；失败只记日志）。 */
    public static void persistMining(AgentModule.ModuleContext ctx, NodeContext nodeCtx,
                                     List<Map<String, Object>> tasks, int cursor) {
        AgentModule.PlanStorePort store = ctx.planStore();
        if (store == null) {
            return;
        }
        String threadId = nodeCtx.config().threadId();
        ThreadId parsed = ThreadId.tryParse(threadId);
        if (parsed == null) {
            return;
        }
        try {
            List<Map<String, Object>> copy = new ArrayList<>(tasks.size());
            for (Map<String, Object> task : tasks) {
                copy.add(new LinkedHashMap<>(task));
            }
            store.savePlan(threadId, parsed.module(), copy, cursor, 0);
        } catch (Exception e) {
            LOG.warn("miner: 进度快照写入失败（不影响图执行）", e);
        }
    }
}
