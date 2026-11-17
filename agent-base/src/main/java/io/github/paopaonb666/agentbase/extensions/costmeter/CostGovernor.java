package io.github.paopaonb666.agentbase.extensions.costmeter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Locale;
import java.util.Map;

/**
 * 预算门（T4.2）：日/月阈值 + warn/block 两档行为。
 *
 * <p>对应 Python 侧 {@code costmeter.CostGovernor}：
 * <ul>
 *   <li><b>block</b>（默认）：超限后 {@link #check()} 抛
 *       {@link CostBudgetExceededException}——invoke 路由转 429，只挡
 *       <b>新的 LLM 消耗</b>；检索、历史、记忆管理等非 LLM 端点照常
 *       （熔断的是电表，不是整个房子）；</li>
 *   <li><b>warn</b>：只告警放行，{@link #status()} 报 {@code warn}；</li>
 *   <li>阈值为 0 表示对应周期不限额。</li>
 * </ul>
 *
 * <p>{@code check()} 里还带 80% 预警（每日至多提醒一次）：让"快没钱了"
 * 先于"没钱"出现——达阈值 80% 时打一条 WARN，同一天内不重复。
 */
public final class CostGovernor {

    private static final Logger LOG = LoggerFactory.getLogger(CostGovernor.class);

    private final double daily;
    private final double monthly;
    private final String action;
    private final CostMeter meter;
    /**
     * 跨 worker 共享计数器（ADR-012，Java 对等移植）：null = 进程内口径。
     * 在场时判定值读 Redis 共享累计（全部 worker 的总和），读取失败回退
     * 进程内聚合值——方向安全：只会少记不误熔断。
     */
    private final RedisCostCounters counters;
    private String warnedDay = "";

    /**
     * 以进程单例计量器（{@link CostMeters#cost()}）构造，供一般装配
     * （对应 Python 侧 {@code CostGovernor(..., meter=COST_METER)}）。
     */
    public CostGovernor(double dailyCny, double monthlyCny, String action) {
        this(dailyCny, monthlyCny, action, CostMeters.cost(), null);
    }

    /** 显式注入计量器（测试 / 多表装配用）。 */
    public CostGovernor(double dailyCny, double monthlyCny, String action, CostMeter meter) {
        this(dailyCny, monthlyCny, action, meter, null);
    }

    /** 注入计量器与共享计数器（ADR-012 多 worker 装配）。 */
    public CostGovernor(double dailyCny, double monthlyCny, String action, CostMeter meter,
            RedisCostCounters counters) {
        this.daily = dailyCny;
        this.monthly = monthlyCny;
        this.action = action;
        this.meter = meter;
        this.counters = counters;
    }

    /**
     * 判定值来源：counters 在场且读取成功 → 共享累计（日, 月）；否则 →
     * 进程内聚合值（Python acheck/astatus 的回退语义对齐）。
     */
    private Map.Entry<Double, Double> decisionTotals() {
        if (counters != null) {
            Map.Entry<Double, Double> shared = counters.totals();
            if (shared != null) {
                return shared;
            }
        }
        return Map.entry(meter.dayCost(), meter.monthCost());
    }

    private boolean exceeded() {
        Map.Entry<Double, Double> t = decisionTotals();
        return (daily > 0 && t.getKey() >= daily)
                || (monthly > 0 && t.getValue() >= monthly);
    }

    /** 预算门前置检查；超限且 action=block 时抛出。 */
    public void check() {
        Map.Entry<Double, Double> t = decisionTotals();
        if (exceeded()) {
            if ("block".equals(action)) {
                throw new CostBudgetExceededException(
                        "cost budget exceeded: 今日 " + fmt4(t.getKey()) + " 元 / 本月 "
                                + fmt4(t.getValue()) + " 元（阈值 " + daily + "/" + monthly + "）");
            }
            LOG.warn("cost: 超出预算阈值仍在运行（action=warn）：今日 {} / 本月 {} 元",
                    fmt4(t.getKey()), fmt4(t.getValue()));
            return;
        }
        // 80% 预警（每日至多提醒一次）：让"快没钱了"先于"没钱"出现。
        String day = LocalDate.now(ZoneId.systemDefault()).toString();
        boolean near = (daily > 0 && t.getKey() >= daily * 0.8)
                || (monthly > 0 && t.getValue() >= monthly * 0.8);
        if (near && !warnedDay.equals(day)) {
            warnedDay = day;
            LOG.warn("cost: 已达预算阈值的 80%（今日 {} / 本月 {} 元）",
                    fmt4(t.getKey()), fmt4(t.getValue()));
        }
    }

    /** health 组件状态：ok | warn | blocked（/health 的 cost 组件用）。 */
    public String status() {
        if (exceeded()) {
            return "block".equals(action) ? "blocked" : "warn";
        }
        return "ok";
    }

    /** 四位小数金额（Locale.ROOT：小数点不随运行环境变逗号）。 */
    private static String fmt4(double value) {
        return String.format(Locale.ROOT, "%.4f", value);
    }
}
