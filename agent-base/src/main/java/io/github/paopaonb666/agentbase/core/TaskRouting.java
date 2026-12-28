package io.github.paopaonb666.agentbase.core;

import io.github.paopaonb666.agentbase.core.config.Settings;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 长任务路由判定（ADR-014 决策 9）：chat 主入口的挖掘意图识别。
 *
 * <p>规则判定、不用 LLM verdict（与 planner 的完成判定同哲学）：判错代价
 * 不对称——普通对话误入 miner 会白付搜索成本，挖掘目标漏判只是回到旧行为，
 * 因此默认模式保守（动词 + 名单类宾语的近邻共现）。正则可经
 * {@code TASK_ROUTING_PATTERNS} 整体替换；编译结果按模式串缓存。
 *
 * <p>对应 Python 侧 {@code core/task_routing.py}。
 */
public final class TaskRouting {

    private static final Map<String, Pattern> COMPILED = new ConcurrentHashMap<>();

    private TaskRouting() {}

    /** 消息是否命中长任务（挖掘）意图。空消息/关闭开关一律否。 */
    public static boolean isLongTask(String message, Settings settings) {
        if (settings == null || !settings.taskRouting.enabled) {
            return false;
        }
        String text = message == null ? "" : message.strip();
        if (text.isEmpty()) {
            return false;
        }
        String pattern = settings.taskRouting.patterns;
        Pattern compiled = COMPILED.computeIfAbsent(pattern, Pattern::compile);
        return compiled.matcher(text).find();
    }
}
