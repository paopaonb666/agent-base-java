package io.github.paopaonb666.agentbase.extensions.costmeter;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.paopaonb666.agentbase.extensions.redissvc.RedisService;

/**
 * 跨 worker 的日/月成本计数器（ADR-012 外置方向 1 的 Java 对等移植）。
 *
 * <p>{@code INCRBYFLOAT} 原子累加，键含日期（{@code cost:day:{YYYY-MM-DD}} /
 * {@code cost:month:{YYYY-MM}}），跨日自然滚动；每次累加都刷新 {@code EXPIRE}
 * （日键 40 天 / 月键 400 天，过期键自动清理）。计数器只承载预算门的
 * <b>共享判定值</b>；明细行仍走 SQL 账本（{@code cost_usage}），两个数据面
 * 互不替代。
 *
 * <p><b>重试粒度是键不是批</b>（Java 侧实现直接规避 Python 分支的
 * counter_backlog 整批重试缺陷——Redis 抖动窗口内整批重加会把共享预算
 * 虚增、提前熔断，违反「只会少记不误熔断」的方向安全不变量）：{@link #feed}
 * 把行聚合成 (键, 增量) 增量后逐键投递，成功的键从积压移除、失败的键留在
 * 积压下轮只重试未完成键——同一个 delta 不会被加两次。{@code
 * incrByFloatWithTtl} 单次 pipeline 投递 INCRBYFLOAT+EXPIRE，崩溃窗口不留
 * 无 TTL 的永生键。积压有界（丢最老，方向安全：只会少记不误熔断）。
 *
 * <p>{@link #totals}：读取当日/当月共享累计；Redis 故障返回 {@code null}，
 * 预算门回退进程内聚合值（方向安全：只会少记不误熔断）。
 */
public final class RedisCostCounters {

    private static final Logger LOG = LoggerFactory.getLogger(RedisCostCounters.class);

    private static final long DAY_TTL_SECONDS = 40L * 24 * 3600;
    private static final long MONTH_TTL_SECONDS = 400L * 24 * 3600;

    /** 键级积压上限（对齐 Python counter_backlog[-10000:] 的量级）。 */
    static final int MAX_BACKLOG = 10_000;

    /** 一条待投递的键级增量（重试的原子单位）。 */
    record CounterDelta(String key, double delta, long ttlSeconds) {
    }

    private final RedisService redis;
    /** 键级积压（key → delta 合并；LinkedHashMap 保插入序，丢最老语义）。 */
    private final Map<String, CounterDelta> backlog = new LinkedHashMap<>();
    private long droppedDeltaCount = 0;

    public RedisCostCounters(RedisService redis) {
        this.redis = redis;
    }

    /**
     * 把一批已成功落库的用量行聚合进键级积压并投递：成功的键清账、失败的
     * 键留在积压下轮重试。<b>调用方只在 SQL 账本 flush 成功后才喂行</b>——
     * 留队重试的行不喂计数器，否则存储恢复后同一批行会重复累加、虚增共享
     * 预算（误熔断方向）。
     */
    public synchronized void feed(List<UsageRecord> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        Map<String, Double> daySums = new LinkedHashMap<>();
        Map<String, Double> monthSums = new LinkedHashMap<>();
        for (UsageRecord row : rows) {
            String day = LocalDate.ofInstant(Instant.ofEpochMilli(Math.round(row.ts() * 1000.0)),
                    ZoneId.systemDefault()).toString();
            daySums.merge(day, row.costCny(), Double::sum);
            monthSums.merge(day.substring(0, 7), row.costCny(), Double::sum);
        }
        List<CounterDelta> deltas = new ArrayList<>(daySums.size() + monthSums.size());
        for (Map.Entry<String, Double> e : daySums.entrySet()) {
            deltas.add(new CounterDelta("cost:day:" + e.getKey(), e.getValue(), DAY_TTL_SECONDS));
        }
        for (Map.Entry<String, Double> e : monthSums.entrySet()) {
            deltas.add(new CounterDelta("cost:month:" + e.getKey(), e.getValue(), MONTH_TTL_SECONDS));
        }
        // 合并进积压（同键多轮失败时 delta 累加，投递仍只发生一次语义）。
        for (CounterDelta d : deltas) {
            backlog.merge(d.key(), d, (oldD, newD) -> new CounterDelta(
                    d.key(), oldD.delta() + newD.delta(), d.ttlSeconds()));
        }
        flushBacklog();
    }

    /** 逐键投递积压：成功的清账，失败的留下轮（键级重试，不重不漏）。 */
    private void flushBacklog() {
        List<String> done = new ArrayList<>();
        for (Map.Entry<String, CounterDelta> e : backlog.entrySet()) {
            CounterDelta d = e.getValue();
            try {
                redis.incrByFloatWithTtl(d.key(), d.delta(), d.ttlSeconds());
                done.add(e.getKey());
            } catch (RuntimeException ex) {
                LOG.warn("cost: Redis 计数器累加失败（SQL 账本照写，键 {} 的差额留在积压下轮重试）",
                        d.key(), ex);
                break; // 顺序投递：第一个失败即停，后面键原样留积压（避免连环告警刷屏）
            }
        }
        for (String key : done) {
            backlog.remove(key);
        }
        while (backlog.size() > MAX_BACKLOG) {
            String oldest = backlog.keySet().iterator().next();
            backlog.remove(oldest);
            droppedDeltaCount++;
        }
    }

    /** 因积压满被丢弃的最老键级增量数（观测口径；方向安全：少记不误熔断）。 */
    public synchronized long droppedDeltaCount() {
        return droppedDeltaCount;
    }

    /** 键级积压存量（观测口径）。 */
    public synchronized int backlogSize() {
        return backlog.size();
    }

    /**
     * 读取当日/当月共享累计；Redis 故障返回 {@code null}（预算门回退
     * 进程内聚合值）。
     */
    public synchronized Map.Entry<Double, Double> totals() {
        String day = LocalDate.now(ZoneId.systemDefault()).toString();
        try {
            String dayValue = redis.get("cost:day:" + day);
            String monthValue = redis.get("cost:month:" + day.substring(0, 7));
            return Map.entry(
                    dayValue == null ? 0.0 : Double.parseDouble(dayValue),
                    monthValue == null ? 0.0 : Double.parseDouble(monthValue));
        } catch (RuntimeException e) {
            LOG.warn("cost: Redis 计数器读取失败，预算门回退进程内聚合值", e);
            return null;
        }
    }
}
