package io.github.paopaonb666.agentbase.extensions.toollog;

import java.util.List;
import java.util.Map;

/**
 * 审计记录器的最小接口；实现必须各自保证线程安全。
 *
 * <p>{@code record()} 同步、非阻塞（内部消化并发）；{@code listForThread()}
 * 返回该线程的记录（时间升序、封顶 {@code limit} 条），视图与
 * {@link ToolCallRecord#asDict()} 同构。
 */
public interface ToolCallRecorder {

    /** 记录一条已完结的工具调用（绝不抛错打断对话）。 */
    void record(ToolCallRecord record);

    /** 某线程的审计记录（时间升序，最多 limit 条）。 */
    List<Map<String, Object>> listForThread(String threadId, int limit);

    /**
     * A-#217 分页形态：{@code offset} 从<b>最新一端</b>跳过（与 #204 线程
     * 列表游标同语义——翻页向更旧的方向走）。default 委托 2 参旧形态
     * （忽略 offset——兼容垫片）；SQL 实现覆写为 LIMIT/OFFSET 下推。
     */
    default List<Map<String, Object>> listForThread(String threadId, int limit, int offset) {
        return listForThread(threadId, limit);
    }

    /**
     * WP4 时间窗形态：{@code since}/{@code until} 为 epoch 秒（含边界）。
     * 默认委托 3 参旧形态（忽略时间窗——兼容垫片）；实现覆写为下推。
     */
    default List<Map<String, Object>> listForThread(String threadId, int limit, int offset,
                                                    Double sinceEpochSeconds,
                                                    Double untilEpochSeconds) {
        return listForThread(threadId, limit, offset);
    }

    /**
     * 某线程在时间窗内的记录总数（WP4 条目 106）；不支持的后端返回 -1
     * （调用方按未知处理，响应 total=null）。
     */
    default long countForThread(String threadId, Double sinceEpochSeconds,
                                Double untilEpochSeconds) {
        return -1;
    }

    /**
     * 删除早于 {@code cutoffEpochSeconds}（epoch 秒）的审计记录，返回删除
     * 行数（WP2 条目 19 保留期清理）。默认 0 = 后端不支持（调用方按跳过处理）。
     */
    default long deleteOlderThan(double cutoffEpochSeconds) {
        return 0;
    }

    /** W11：按 run 查询工具调用审计（时间升序；limit/offset 从最新一端翻页）。 */
    default List<Map<String, Object>> listForRun(String runId, int limit, int offset) {
        return List.of();
    }

    /** W11：按 call_id 精确查询一条工具调用审计。 */
    default java.util.Optional<Map<String, Object>> findByCallId(String callId) {
        return java.util.Optional.empty();
    }

    /** W11：按 run 导出 JSONL（无记录返回空串）。 */
    default String exportJsonl(String runId) {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> row : listForRun(runId, 10000, 0)) {
            try {
                sb.append(new com.fasterxml.jackson.databind.ObjectMapper()
                        .writeValueAsString(row)).append('\n');
            } catch (Exception ignored) {
            }
        }
        return sb.toString();
    }

    /** 释放后台资源（写线程/连接）；默认无操作。 */
    default void close() {}
}
