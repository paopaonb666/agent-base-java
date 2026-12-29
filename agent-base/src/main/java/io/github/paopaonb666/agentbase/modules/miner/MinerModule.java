package io.github.paopaonb666.agentbase.modules.miner;

import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.tools.AgentTool;
import io.github.paopaonb666.agentbase.modules.miner.graph.MinerGraphs;

import java.util.List;

/**
 * 数据挖掘管线模块（ADR-014）：规划→发现→抽取→合并→报告——对应 Python 侧
 * {@code modules/miner/module.py}。
 *
 * <p>结构化实体挖掘专用——与 chat 的 ReAct 循环本质不同：搜索摘要只进
 * 抽取通道，产出是 CSV/JSON/Markdown 产物而不是对话文本；抽取扇出有界
 * 并发、逐候选幂等，长任务可断点续跑。
 */
public final class MinerModule implements AgentModule {

    public static final String MODULE_NAME = "miner";

    @Override
    public String name() {
        return MODULE_NAME;
    }

    @Override
    public String description() {
        return "把挖掘目标转化为结构化数据集（发现→抽取→去重→产物导出）";
    }

    @Override
    public CompiledGraph buildGraph(ModuleContext ctx) {
        return MinerGraphs.buildMinerGraph(ctx);
    }

    @Override
    public List<AgentTool> getTools() {
        return List.of();
    }
}
