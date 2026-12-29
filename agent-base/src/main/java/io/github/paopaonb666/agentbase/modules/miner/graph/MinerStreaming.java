package io.github.paopaonb666.agentbase.modules.miner.graph;

import io.github.paopaonb666.agentbase.core.graph.NodeContext;
import io.github.paopaonb666.agentbase.extensions.events.Events;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * miner 的进度事件与展示任务表（ADR-014）——对应 Python 侧
 * {@code modules/miner/streaming.py}。
 *
 * <p>载荷与 {@link Events.PlanEvent} 一一对应，服务器侧校验后透传；
 * 不在图执行上下文时静默放弃（与 planner.streaming 同款旁路语义）。
 */
public final class MinerStreaming {

    private MinerStreaming() {}

    /** 构造全量展示任务表（plan 契约的最小字段：id/goal/status）。 */
    public static List<Map<String, Object>> displayTasks(List<Map<String, Object>> candidates,
                                                         boolean discovered, boolean merged,
                                                         boolean reported) {
        List<Map<String, Object>> tasks = new ArrayList<>();
        tasks.add(task(1, "发现候选实体", status(discovered, true)));
        int nextId = 2;
        for (Map<String, Object> candidate : candidates) {
            String name = MinerState.str(candidate, "name");
            if (name.isEmpty()) {
                name = "（未名）";
            }
            String unit = MinerState.str(candidate, "unit");
            String note = MinerState.str(candidate, "note");
            String goal = "抽取：" + name
                    + (unit.isEmpty() ? "" : " @ " + unit)
                    + (note.isEmpty() ? "" : "（" + note + "）");
            String status = MinerState.str(candidate, "status");
            Map<String, Object> row = task(nextId, goal, status.isEmpty() ? "pending" : status);
            row.put("candidate_id", candidate.get("id"));
            tasks.add(row);
            nextId++;
        }
        tasks.add(task(nextId, "合并去重", status(merged, false)));
        tasks.add(task(nextId + 1, "生成报告产物", status(reported, false)));
        return tasks;
    }

    private static Map<String, Object> task(int id, String goal, String status) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("goal", goal);
        row.put("status", status);
        return row;
    }

    private static String status(boolean done, boolean running) {
        if (done) {
            return "done";
        }
        return running ? "running" : "pending";
    }

    /** 发送全量任务清单（前端整表替换）。status 见 PlanEvent 契约。 */
    public static void emitPlan(NodeContext nodeCtx, List<Map<String, Object>> tasks,
                                String status, String detail) {
        List<Events.PlanTask> plan = new ArrayList<>(tasks.size());
        for (Map<String, Object> task : tasks) {
            plan.add(new Events.PlanTask(
                    MinerState.intOf(task, "id"),
                    MinerState.str(task, "goal"),
                    MinerState.str(task, "status")));
        }
        nodeCtx.emit(new Events.PlanEvent(status, plan,
                detail == null || detail.isEmpty() ? null : detail));
    }

    /** 发送来源卡片（复用 SourcesEvent 契约）。 */
    public static void emitSources(NodeContext nodeCtx, List<Events.Source> sources) {
        nodeCtx.emit(new Events.SourcesEvent(sources));
    }
}
