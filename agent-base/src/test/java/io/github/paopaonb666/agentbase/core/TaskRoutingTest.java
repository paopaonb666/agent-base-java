package io.github.paopaonb666.agentbase.core;

import io.github.paopaonb666.agentbase.core.config.Settings;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 长任务路由判定（ADR-014 决策 9）——对齐 Python
 * tests/test_task_routing_invoke.py 的规则判定矩阵。
 */
class TaskRoutingTest {

    private static Settings settings(Map<String, String> overrides) {
        java.util.Map<String, String> env = new java.util.LinkedHashMap<>();
        env.put("ENV", "development");
        env.putAll(overrides);
        return Settings.load(env, null);
    }

    @Test
    void classificationMatrixMatchesPython() {
        Settings s = settings(Map.of());
        List<String> positives = List.of(
                "挖掘我国的所有万人领军专家，姓名 单位 入选年份 研究领域 职务 导师等",
                "整理第三批万人计划名单",
                "把历届获奖者整理成表格",
                "采集全国高新技术企业名录",
                "帮我抓取全国院士名单，输出成csv",
                "挖出这些学者的姓名、单位、职务、导师");
        for (String text : positives) {
            assertTrue(TaskRouting.isLongTask(text, s), "应命中挖掘意图：" + text);
        }
        List<String> negatives = List.of(
                "帮我整理一下这个文档的要点，列个清单",
                "不要挖掘名单，就随便聊聊",
                "把这篇小说的人物关系梳理成列表",
                "深入挖掘一下这个角色台词背后的心理，列个数据表",
                "我的姓名和单位是什么来着？帮我看看",
                "无需挖掘，先随便聊聊名单的事",
                "把这段代码里的错误整理出来",
                "帮我生成一张请假条的模板",
                "挖掘这篇文章的深层含义",
                "你好，今天天气怎么样",
                "帮我写一首关于春天的诗",
                "总结一下今天的会议内容",
                "");
        for (String text : negatives) {
            assertFalse(TaskRouting.isLongTask(text, s), "不应命中挖掘意图：" + text);
        }
    }

    @Test
    void disabledSwitchAlwaysFalse() {
        Settings s = settings(Map.of("TASK_ROUTING_ENABLED", "false"));
        assertFalse(TaskRouting.isLongTask("挖掘领军人才名单", s));
    }

    @Test
    void customPatternsReplaceDefaults() {
        Settings s = settings(Map.of("TASK_ROUTING_PATTERNS", "挖矿|长时间任务"));
        assertTrue(TaskRouting.isLongTask("启动一个长时间任务", s));
        assertFalse(TaskRouting.isLongTask("挖掘领军人才名单", s));
    }

    @Test
    void invalidPatternFailsFast() {
        Settings.SettingsError error = assertThrows(Settings.SettingsError.class,
                () -> settings(Map.of("TASK_ROUTING_PATTERNS", "(未闭合[括号")));
        assertTrue(error.getMessage().contains("TASK_ROUTING_PATTERNS"), error.getMessage());
    }
}
