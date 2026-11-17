package io.github.paopaonb666.agentbase.core.graphs;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import io.github.paopaonb666.agentbase.core.tools.ApprovalLedger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GUI 验收三轮 R3-D2 回归锁：审批门判定返回待审批调用明细（id/name），
 * 落盘进 pending_approval 标记后审批端点可校验 call_id、GUI 可渲染逐调用
 * 按钮——此前 execute 子任务内暂停只有 detail 摘要、调用 id 不可发现，
 * 审批三路死锁（GUI 死卡/approve 404/resume 无限环）。另锁 byTool 决定
 * 回退：execute 子任务重跑（resume 续跑）重新生成 provider call_id，门
 * 判定按工具名延续既有批准/拒绝，不产生二段式审批。
 */
class ToolApprovalGateCallsTest {

    private static final Set<String> DANGEROUS = ToolApprovalGate.parseDangerous("current_time");

    private static ToolExecutionRequest call(String id, String tool) {
        return ToolExecutionRequest.builder().id(id).name(tool).arguments("{}").build();
    }

    @AfterEach
    void cleanLedger() {
        ApprovalLedger.clear("r3d2", "c1");
        ApprovalLedger.clearWithTool("r3d2", "c1", "current_time");
        ApprovalLedger.clearWithTool("r3d2", "regen", "current_time");
    }

    @Test
    void evaluateReturnsCallsAlongsideDetail() {
        ToolApprovalGate.PauseDecision decision = ToolApprovalGate.evaluate(
                List.of(call("c1", "current_time"), call("c2", "calculator")),
                DANGEROUS, "r3d2", 600);
        assertNotNull(decision);
        assertEquals("pending_calls=1;tools=current_time", decision.detail());
        assertEquals(1, decision.calls().size());
        Map<String, Object> entry = decision.calls().get(0);
        assertEquals("c1", String.valueOf(entry.get("id")));
        assertEquals("current_time", String.valueOf(entry.get("name")));
        // pauseReason 兼容形态 = evaluate().detail()。
        assertEquals(decision.detail(),
                ToolApprovalGate.pauseReason(
                        List.of(call("c1", "current_time")), DANGEROUS, "r3d2", 600));
    }

    @Test
    void byToolFallbackContinuesDecisionAcrossRegeneratedCallIds() {
        // 第一轮：call_id c1 被批准（审批端点带工具名落账）。
        ApprovalLedger.recordWithTool("r3d2", "c1", "current_time", true);
        // 第二轮（resume 重跑 execute）：provider 重新生成 call_id "regen"——
        // 门判定按工具名回退延续批准（此前 ABSENT → 再次暂停 = 二段式审批）。
        assertNull(ToolApprovalGate.pauseReason(
                List.of(call("regen", "current_time")), DANGEROUS, "r3d2", 600));
        // 拒绝同口径：byTool 拒绝 → hintText 给拒绝文本（不执行）。
        ApprovalLedger.recordWithTool("r3d2x", "c9", "current_time", false);
        String hint = ToolApprovalGate.hintText(
                call("fresh-id", "current_time"), DANGEROUS, "r3d2x", 600);
        assertTrue(hint.contains("已被用户拒绝"), hint);
        ApprovalLedger.clearWithTool("r3d2x", "c9", "current_time");
    }

    @Test
    void derivedNamespaceContinuesDecisionViaModuleScope() {
        // R3-D3 + 审查 P1-3：父审批端点从 handoff_target 解析出模块后落
        // 模块作用域键（parent@module|tool）——子代理派生线程
        // （parent@module）的 byTool 回退命中它，一次批准放行子代理。
        ApprovalLedger.recordWithToolScope("sup:parent", "c1", "current_time", true, "chat");
        try {
            assertNull(ToolApprovalGate.pauseReason(
                    List.of(call("regen-child", "current_time")),
                    DANGEROUS, "sup:parent@chat", 600));
        } finally {
            ApprovalLedger.clearWithTool("sup:parent", "c1", "current_time");
            ApprovalLedger.clearWithTool("sup:parent@chat", "regen-child", "current_time");
        }
    }

    @Test
    void derivedNamespaceScopeDoesNotLeakAcrossModules() {
        // 审查 P1-3 回归锁：chat 子代理的批准不得放行 writer 子代理的同名
        // 危险工具——旧的无模块维度回退（parent|tool）会让 writer 首跑同名
        // 工具时命中 chat 的批准，未经审批直接执行。
        ApprovalLedger.recordWithToolScope("sup:p", "c1", "current_time", true, "chat");
        try {
            assertNotNull(ToolApprovalGate.pauseReason(
                    List.of(call("w1", "current_time")), DANGEROUS, "sup:p@writer", 600),
                    "writer 子代理的同名工具必须重新进审批（作用域隔离）");
        } finally {
            ApprovalLedger.clearWithTool("sup:p", "c1", "current_time");
            ApprovalLedger.clearWithTool("sup:p@chat", "c1", "current_time");
        }
    }

    @Test
    void rejectedByToolDecisionIsConsumedNotSticky() {
        // 审查 P1-2 回归锁：拒绝决定经 byTool 延续被消费后，BY_TOOL 键必须
        // 清掉——否则同线程后续任何同名调用（参数已调整过的）继续被拒到
        // TTL/重启（拒绝粘滞：提示文本让模型「调整方案」，实际永久拒绝）。
        ApprovalLedger.recordWithTool("sticky", "c1", "current_time", false);
        try {
            String first = ToolApprovalGate.hintText(
                    call("x1", "current_time"), DANGEROUS, "sticky", 600);
            assertTrue(first.contains("已被用户拒绝"), first);
            assertNotNull(ToolApprovalGate.pauseReason(
                    List.of(call("x2", "current_time")), DANGEROUS, "sticky", 600),
                    "决定已消费：调整参数后的新调用重新进审批，不再粘滞拒绝");
        } finally {
            ApprovalLedger.clear("sticky", "c1");
            ApprovalLedger.clearWithTool("sticky", "x1", "current_time");
        }
    }

    @Test
    void expiredByToolDecisionIsConsumedAndSelfHeals() throws Exception {
        // 审查 P1-2 EXPIRED 分支回归锁：decisionForTool 恒 consume=false 的
        // 旧实现让 BY_TOOL 过期条目永远清不掉（该线程该工具每轮都回
        // 「审批已超时」直到重启）。消费后重新进审批。
        ApprovalLedger.recordWithTool("expT", "c1", "current_time", true);
        try {
            Thread.sleep(1100);
            String hint = ToolApprovalGate.hintText(
                    call("y1", "current_time"), DANGEROUS, "expT", 1);
            assertTrue(hint.contains("审批已超时"), hint);
            assertNotNull(ToolApprovalGate.pauseReason(
                    List.of(call("y2", "current_time")), DANGEROUS, "expT", 1),
                    "过期决定已消费：后续调用重新进审批（自愈）");
        } finally {
            ApprovalLedger.clear("expT", "c1");
            ApprovalLedger.clearWithTool("expT", "y1", "current_time");
        }
    }

    @Test
    void blankIdCallsSkipThePauseInsteadOfDeadlockingIt() {
        // 审查 P2-11 回归锁：call_id 为空的危险调用不进待审批清单——
        // 审批端点以 call_id 为路由段，空 id 永远无法被审批，进清单只会把
        // 整批拖进「等一个等不来的决定」死锁；执行路径到 hintText 的
        // ABSENT 防御分支结构化拒绝。
        ToolExecutionRequest noId = ToolExecutionRequest.builder()
                .id("").name("current_time").arguments("{}").build();
        assertNull(ToolApprovalGate.evaluate(List.of(noId), DANGEROUS, "blankid", 600),
                "空 id 调用不暂停（否则首次审批即死路）");
        String hint = ToolApprovalGate.hintText(noId, DANGEROUS, "blankid", 600);
        assertNotNull(hint, "执行路径的 ABSENT 防御分支给出结构化拒绝");
        assertTrue(hint.contains("缺少审批决定"), hint);
    }
}
