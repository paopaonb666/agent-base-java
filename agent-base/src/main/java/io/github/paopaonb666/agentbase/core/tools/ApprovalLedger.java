package io.github.paopaonb666.agentbase.core.tools;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 工具审批决定账本（A-#26）：threadId+provider call_id → 批准/拒绝。
 * 静态进程级（与 THREAD_LOCKS 同口径——单进程部署语义）；键用 provider
 * 侧 tool_call id（快照悬挂 AiMessage 的 id 在续跑时稳定，审计 callId
 * 不是）。决定带时间戳，消费方按 TTL 判过期（过期=视同拒绝，提示文本
 * 说明超时）；决定被消费（工具执行或回喂拒绝文本）后由消费方清除。
 *
 * <p>GUI 验收三轮 R3-D2：另维护「threadId+工具名 → 最近决定」副索引——
 * planner execute 子任务重跑（含 resume 续跑）会重新生成 provider call_id，
 * 门判定对 ABSENT 调用按工具名回退查询（ToolApprovalGate.statusOf），批准
 * /拒绝一次即对重生成的同名调用生效，不产生二段式审批。副索引与主索引
 * 同写同清；TTL 判定同口径。派生命名空间（supervisor 子线程
 * {@code <父线程>@<模块>}）的查询回退父线程键——父审批端点落账在父线程，
 * 子代理内的同名调用凭此延续决定（R3-D3 配套）。
 */
public final class ApprovalLedger {

    /** 决定状态（消费方视角）。 */
    public enum Status {
        /** 无决定（调用方不该执行——pause 分支的前提）。 */
        ABSENT,
        /** 已批准：正常执行。 */
        APPROVED,
        /** 已拒绝：回喂拒绝文本，不执行。 */
        REJECTED,
        /** 决定超时未被消费：视同拒绝（提示文本说明超时）。 */
        EXPIRED
    }

    public record Decision(boolean approved, long decidedAtMillis) {
    }

    private static final ConcurrentHashMap<String, Decision> LEDGER = new ConcurrentHashMap<>();
    /**
     * 副索引：threadId|toolName → 最近决定（R3-D2 byTool 回退查询）；派生
     * 作用域键 {@code parent|module|toolName}（R3-D3 配套 + 审查 P1-3 修复
     * ——回退键带模块维度后，父线程 A 子代理的批准不再放行父线程 B 子
     * 代理的同名工具）。
     *
     * <p><b>已知取舍（登记，审查 P1-2）</b>：APPROVED 决定落在 byTool 后
     * 不在消费点清除——TTL 窗口内同线程（或派生作用域）同名工具的后续
     * 调用全部免审（参数不限）。「逐调用审批」实际退化为「工具名级 TTL
     * 白名单」；这是两段式审批延续（execute 重跑再生 call_id 不再拦）的
     * 直接代价，收缩需改为按调用参数指纹匹配，登记后另行评估。
     */
    private static final ConcurrentHashMap<String, Decision> BY_TOOL = new ConcurrentHashMap<>();

    /**
     * 账本容量上限（审查 F-12）：进程级常驻 map（与 THREAD_LOCKS 同口径）
     * 此前无界增长——APPROVED 决定没有任何清除点，键空间随线程数 × call
     * 数缓慢膨胀。超限按决定时刻淘汰最旧一批。
     *
     * <p><b>方向安全</b>：淘汰 APPROVED 决定 = 门判定回到 ABSENT → 重新
     * 暂停等审批（绝不产生未授权执行）；淘汰 REJECTED = 用户需再答一次
     * （体验侧）。包私有非 final 供测试注入小容量。
     */
    static int MAX_ENTRIES = 10_000;

    private ApprovalLedger() {
    }

    private static String key(String threadId, String callId) {
        return threadId + "|" + callId;
    }

    private static String toolKey(String threadId, String toolName) {
        return threadId + "|" + toolName;
    }

    /** 有界写入：put 后超限淘汰最旧决定（按 decidedAtMillis，批量 ~10%）。 */
    private static void putBounded(ConcurrentHashMap<String, Decision> map, String key,
                                   Decision decision) {
        map.put(key, decision);
        evictIfOverflow(map);
    }

    private static void evictIfOverflow(ConcurrentHashMap<String, Decision> map) {
        if (map.size() <= MAX_ENTRIES) {
            return;
        }
        // 触发频率 = 每越限一次（淘汰后回落到 MAX 以下，约每 MAX/10 次插入
        // 一次），全量排序成本可接受；条件删除防并发窗口误删刚 record 的新值
        // （与 status 的 P2-9 同款语义）。
        List<Map.Entry<String, Decision>> entries = new ArrayList<>(map.entrySet());
        entries.sort(Comparator.comparingLong(e -> e.getValue().decidedAtMillis()));
        int toRemove = Math.max(1, MAX_ENTRIES / 10);
        for (int i = 0; i < Math.min(toRemove, entries.size()); i++) {
            Map.Entry<String, Decision> entry = entries.get(i);
            map.remove(entry.getKey(), entry.getValue());
        }
    }

    /** 记录审批决定（审批端点调用；重复决定覆盖——最后一次为准）。 */
    public static void record(String threadId, String callId, boolean approved) {
        putBounded(LEDGER, key(threadId, callId), new Decision(approved, System.currentTimeMillis()));
    }

    /** 记录审批决定并同步 byTool 副索引（R3-D2：审批端点携带工具名时用）。 */
    public static void recordWithTool(String threadId, String callId, String toolName,
                                      boolean approved) {
        Decision decision = new Decision(approved, System.currentTimeMillis());
        putBounded(LEDGER, key(threadId, callId), decision);
        if (toolName != null && !toolName.isEmpty()) {
            putBounded(BY_TOOL, toolKey(threadId, toolName), decision);
        }
    }

    /**
     * 记录审批决定并同步 byTool 副索引的<b>派生作用域键</b>（审查 P1-3）：
     * {@code moduleScope} 非空时额外写 {@code parent|module|toolName}——
     * 审批端点从 pause marker 的 {@code handoff_target=<module>} 解析出
     * 子代理模块后调用；子代理派生线程（{@code parent@module}）的 byTool
     * 回退凭此延续决定，且只延续到<b>同一模块</b>的同名工具。
     */
    public static void recordWithToolScope(String threadId, String callId, String toolName,
                                           boolean approved, String moduleScope) {
        recordWithTool(threadId, callId, toolName, approved);
        if (toolName != null && !toolName.isEmpty()
                && moduleScope != null && !moduleScope.isEmpty()) {
            putBounded(BY_TOOL, toolKey(threadId + "@" + moduleScope, toolName),
                    new Decision(approved, System.currentTimeMillis()));
        }
    }

    /** 测试注记形态：显式决定时刻（超时路径的确定性验证）。 */
    public static void recordAt(String threadId, String callId, boolean approved,
                                long decidedAtMillis) {
        putBounded(LEDGER, key(threadId, callId), new Decision(approved, decidedAtMillis));
    }

    /** 测试注记形态：recordWithTool 的显式决定时刻（淘汰序的确定性验证）。 */
    static void recordWithToolAt(String threadId, String callId, String toolName,
                                 boolean approved, long decidedAtMillis) {
        Decision decision = new Decision(approved, decidedAtMillis);
        putBounded(LEDGER, key(threadId, callId), decision);
        if (toolName != null && !toolName.isEmpty()) {
            putBounded(BY_TOOL, toolKey(threadId, toolName), decision);
        }
    }

    /** 测试清理：清空两账（JVM 级静态 map——容量语义测试需要空表基准）。 */
    static void clearAllForTest() {
        LEDGER.clear();
        BY_TOOL.clear();
    }

    /**
     * 查决定状态：无记录=ABSENT；记录过期（{@code ttlSeconds > 0} 且超过
     * 有效期）返回 EXPIRED 并清除记录；否则 APPROVED/REJECTED。
     */
    public static Status status(String threadId, String callId, long ttlSeconds) {
        return status(threadId, callId, ttlSeconds, true);
    }

    /**
     * 查决定状态，{@code consumeExpired} 决定 EXPIRED 时是否同时清除记录。
     * 消费方（hintText / ExecuteNode 的回喂与执行点）用 true——过期即消费；
     * 判定方用 false：同一门判定里 pauseReason 先问、hintText 后问，判定
     * 阶段若把过期记录提前清掉，回喂文本只能落到 ABSENT 分支（GUI 验收
     * 二轮 D6：「缺少审批决定」冒充「审批已超时」，模型收到错误归因）。
     *
     * <p>过期清除用<b>条件删除</b>（审查 P2-9）：读-判-删三步非原子——
     * 并发窗口里别处刚 record 的新决定会被无条件的 {@code remove(key)}
     * 误删；{@code remove(key, decision)} 只删本次读到的旧值。
     */
    public static Status status(String threadId, String callId, long ttlSeconds,
                                boolean consumeExpired) {
        Decision decision = LEDGER.get(key(threadId, callId));
        if (decision == null) {
            return Status.ABSENT;
        }
        if (ttlSeconds > 0
                && System.currentTimeMillis() - decision.decidedAtMillis() > ttlSeconds * 1000L) {
            if (consumeExpired) {
                LEDGER.remove(key(threadId, callId), decision);
            }
            return Status.EXPIRED;
        }
        return decision.approved() ? Status.APPROVED : Status.REJECTED;
    }

    /**
     * byTool 回退查询（R3-D2）：同线程+同工具名的最近决定。call_id 精确
     * 查询 ABSENT 时由门判定调用——execute 子任务重跑重新生成的调用凭此
     * 延续既有决定。{@code threadId} 为派生命名空间（含 {@code @}）时回退
     * <b>模块作用域</b>父键 {@code parent|module|toolName}（审查 P1-3：此
     * 前回退父线程无模块维度——父线程下其他子代理的同名工具会命中本作
     * 用域的批准，未经审批直接执行）；直接派生键自身（{@code parent@module}）
     * 命中的记录由 {@link #recordWithToolScope} 落账，无需再回退。
     */
    public static Status decisionForTool(String threadId, String toolName, long ttlSeconds,
                                         boolean consume) {
        if (toolName == null || toolName.isEmpty()) {
            return Status.ABSENT;
        }
        String matchedKey = toolKey(threadId, toolName);
        Decision decision = BY_TOOL.get(matchedKey);
        if (decision == null && threadId.contains("@")) {
            String base = threadId.substring(0, threadId.indexOf('@'));
            String module = threadId.substring(threadId.indexOf('@') + 1);
            if (!module.isEmpty()) {
                matchedKey = toolKey(base + "@" + module, toolName);
                decision = BY_TOOL.get(matchedKey);
            }
        }
        if (decision == null) {
            return Status.ABSENT;
        }
        if (ttlSeconds > 0
                && System.currentTimeMillis() - decision.decidedAtMillis() > ttlSeconds * 1000L) {
            if (consume) {
                BY_TOOL.remove(matchedKey, decision);
            }
            return Status.EXPIRED;
        }
        return decision.approved() ? Status.APPROVED : Status.REJECTED;
    }

    /** 决定已被消费（执行或回喂拒绝文本）后清除。 */
    public static void clear(String threadId, String callId) {
        LEDGER.remove(key(threadId, callId));
    }

    /**
     * 精确清除并同步副索引（R3-D2）：{@code toolName} 非空时 byTool 回退
     * 一并失效（决定被消费后，重生成调用不应再延续旧决定）。
     */
    public static void clearWithTool(String threadId, String callId, String toolName) {
        clear(threadId, callId);
        if (toolName != null && !toolName.isEmpty()) {
            BY_TOOL.remove(toolKey(threadId, toolName));
        }
    }
}
