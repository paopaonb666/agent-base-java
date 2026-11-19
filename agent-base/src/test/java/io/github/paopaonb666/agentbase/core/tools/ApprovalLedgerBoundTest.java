package io.github.paopaonb666.agentbase.core.tools;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 审批账本有界淘汰（审查 F-12）：APPROVED 决定没有任何消费清除点（两段式
 * 审批语义，P1-2 登记），进程级 map 此前无界增长——超限按决定时刻淘汰最旧。
 * 方向安全：淘汰 APPROVED = 门判定回到 ABSENT → 重新暂停等审批。
 *
 * <p>账本是 JVM 级静态 map：每个用例先 {@code clearAllForTest} 建立空表
 * 基准（外来遗留条目会改变淘汰序），决定时刻全部显式注入保证确定性。
 */
class ApprovalLedgerBoundTest {

    private int originalMax;

    @BeforeEach
    void resetLedger() {
        ApprovalLedger.clearAllForTest();
        originalMax = ApprovalLedger.MAX_ENTRIES;
    }

    @AfterEach
    void restoreCapacity() {
        ApprovalLedger.MAX_ENTRIES = originalMax;
        ApprovalLedger.clearAllForTest();
    }

    @Test
    void ledgerEvictsOldestWhenOverCapacity() {
        ApprovalLedger.MAX_ENTRIES = 8;
        for (int i = 0; i < 12; i++) {
            ApprovalLedger.recordAt("t-evict", "c" + i, i % 2 == 0, 1_000L + i);
        }
        // 12 > 8：最旧 4 条（c0..c3）被逐，新决定全部可用。
        assertEquals(ApprovalLedger.Status.ABSENT,
                ApprovalLedger.status("t-evict", "c0", 0), "最旧决定被淘汰");
        assertEquals(ApprovalLedger.Status.ABSENT,
                ApprovalLedger.status("t-evict", "c3", 0));
        assertEquals(ApprovalLedger.Status.APPROVED,
                ApprovalLedger.status("t-evict", "c4", 0), "阈值边缘保留");
        assertEquals(ApprovalLedger.Status.REJECTED,
                ApprovalLedger.status("t-evict", "c11", 0), "最新决定保留");
    }

    @Test
    void byToolIndexEvictsUnderTheSameBound() {
        ApprovalLedger.MAX_ENTRIES = 4;
        for (int i = 0; i < 7; i++) {
            ApprovalLedger.recordWithToolAt("t-evict", "d" + i, "tool-" + i, true, 2_000L + i);
        }
        // 7 > 4：最旧 3 条（tool-0..tool-2）被逐，最新保留。
        assertEquals(ApprovalLedger.Status.ABSENT,
                ApprovalLedger.decisionForTool("t-evict", "tool-0", 0, false));
        assertEquals(ApprovalLedger.Status.ABSENT,
                ApprovalLedger.decisionForTool("t-evict", "tool-2", 0, false));
        assertEquals(ApprovalLedger.Status.APPROVED,
                ApprovalLedger.decisionForTool("t-evict", "tool-3", 0, false), "阈值边缘保留");
        assertEquals(ApprovalLedger.Status.APPROVED,
                ApprovalLedger.decisionForTool("t-evict", "tool-6", 0, false), "最新决定保留");
    }

    @Test
    void defaultCapacityNeverTriggersInNormalUse() {
        // 默认上限 10_000：正常使用量级永不触发（既有行为零扰动）。
        assertTrue(ApprovalLedger.MAX_ENTRIES >= 10_000);
        for (int i = 0; i < 100; i++) {
            ApprovalLedger.recordAt("t-evict", "d" + i, true, 3_000L + i);
        }
        assertEquals(ApprovalLedger.Status.APPROVED,
                ApprovalLedger.status("t-evict", "d0", 0), "容量内零淘汰");
    }
}
