package io.github.paopaonb666.agentbase.modules.planner.graph;

/**
 * planner 的中文提示词（B2）——对应 Python 侧
 * {@code modules/planner/prompts.py}，文案逐字复制（给模型看的 prompt
 * 是设计依据的一部分）。占位符按 Python {@code str.format} 的语义换成
 * {@code %s/%d}；PLAN_PROMPT 首行在 Python 源里是反斜杠续行（无换行），
 * 此处保持同一字面形态。
 */
public final class PlannerPrompts {

    private PlannerPrompts() {}

    /** 拆解子任务（plan / 首次与重试共用；重试时在末尾追加解析失败反馈）。 */
    public static String plan(int maxSubtasks, String goal) {
        return """
                你是任务规划器。把用户请求拆解为有序、可独立验证的子任务（最多 %d 条）。
                只输出 JSON 数组，不要输出任何其他文字，格式：
                [{"id": 1, "goal": "一句话目标"}, ...]
                简单请求输出单条。请求：%s""".formatted(maxSubtasks, goal);
    }

    /** 预算内重规划：只输出剩余需要执行的子任务，保留已完成结果不再规划。 */
    public static String replan(String goal, String done, String failed, int maxSubtasks) {
        return replan(goal, done, failed, "（无）", maxSubtasks);
    }

    public static String replan(String goal, String done, String failed, String pending,
                                int maxSubtasks) {
        return """
                你是任务规划器。一次多步执行中有子任务失败了，请重新规划剩余工作。
                总目标：%s

                已完成的子任务（不要重复规划）：
                %s

                失败的子任务及原因：
                %s

                尚未开始、仍然需要的子任务（不要重复规划，除非目标已由失败子任务覆盖）：
                %s

                请输出新的 JSON 数组，只包含**剩余需要执行**的子任务（最多 %d 条），格式：
                [{"id": 1, "goal": "一句话目标"}, ...]
                只输出 JSON 数组，不要输出任何其他文字。""".formatted(goal, done, failed, pending, maxSubtasks);
    }

    /**
     * 恒定纪律前缀（目录 #54）：跨子任务逐字节稳定——它是 execute 输入的
     * 首条消息，供应商前缀缓存从它起算。goal/done/current 三个逐子任务
     * 变化的插值拆到 {@link #executeTask}，由节点贴尾注入。
     */
    public static final String EXECUTE_SYSTEM =
            "你正在执行一个多步计划中的一个子任务。"
                    + "围绕当前子任务工作（可用工具）；完成后用一段话总结结果，不要再调用工具。";

    /** 子任务执行变量段（贴尾 HumanMessage；对应 Python EXECUTE_TASK_TEMPLATE）。 */
    public static String executeTask(String goal, String done, String current) {
        return """
                总目标：%s
                已完成子任务及其结果：
                %s
                当前子任务：%s""".formatted(goal, done, current);
    }

    /**
     * 恒定段（目录 #4/#55）：synthesize 无工具、无工具往返，执行历史对综合
     * 是纯浪费——只发子任务清单摘要与原始 goal。
     */
    public static final String SYNTH_SYSTEM =
            "你是执行总结者。把子任务清单与各自结果综合成给用户的连贯最终答复；"
                    + "如实标注未完成/失败的子任务，不要虚构。";

    /** 最终综合变量段（贴尾 HumanMessage；对应 Python SYNTH_TASK_TEMPLATE）。 */
    public static String synthTask(String plan, String goal) {
        return """
                子任务清单：
                %s

                用户原始目标：%s""".formatted(plan, goal);
    }

    /** 语义判分（#63，PLANNER_VERDICT=llm）：对照目标判定输出达成度。 */
    public static String verdict(String goal, String summary, int maxChars) {
        String clipped = summary.substring(0, Math.min(summary.length(), maxChars));
        return """
                你是子任务完成度的裁判。对照目标判断输出是否达成了目标。
                目标：%s
                输出：%s
                只回答一行，格式固定为：done 或 failed 或 partial，加一个空格，再加一句话理由。
                - done：目标已达成；
                - partial：部分达成（缺了一部分但方向正确）；
                - failed：跑题/未达成/明显错误。""".formatted(goal, clipped);
    }
}
