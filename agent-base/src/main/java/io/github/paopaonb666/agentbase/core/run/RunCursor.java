package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.graph.GraphState;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 持久化游标信封（v3 §2）：{@code state.extra.__run_cursor}。
 * 归属只看 {@code run_id}（不看 attempt）；attempt/lease_epoch 仅作审计。
 */
public record RunCursor(int v, String runId, int attempt, long leaseEpoch,
                        String next, boolean inputApplied) {

    public static final String EXTRA_KEY = "__run_cursor";
    public static final int VERSION = 1;

    public RunCursor {
        if (v < 1) {
            throw new IllegalArgumentException("cursor v 必须 >= 1");
        }
        if (runId == null || runId.isEmpty()) {
            throw new IllegalArgumentException("cursor run_id 不能为空");
        }
        if (next == null || next.isEmpty()) {
            throw new IllegalArgumentException("cursor next 不能为空");
        }
        attempt = Math.max(0, attempt);
        leaseEpoch = Math.max(0L, leaseEpoch);
    }

    public boolean ownedBy(String candidateRunId) {
        return runId.equals(candidateRunId);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("v", v);
        map.put("run_id", runId);
        map.put("attempt", attempt);
        map.put("lease_epoch", leaseEpoch);
        map.put("next", next);
        map.put("input_applied", inputApplied);
        return map;
    }

    /** 读取游标；缺失或结构非法返回 null（旧快照按无游标处理）。 */
    public static RunCursor read(GraphState state) {
        if (state == null) {
            return null;
        }
        Object raw = state.extra().get(EXTRA_KEY);
        if (!(raw instanceof Map<?, ?> map)) {
            return null;
        }
        Object next = map.get("next");
        Object runId = map.get("run_id");
        if (!(next instanceof String nextValue) || nextValue.isEmpty()
                || !(runId instanceof String runIdValue) || runIdValue.isEmpty()) {
            return null;
        }
        int v = intOf(map.get("v"), VERSION);
        int attempt = intOf(map.get("attempt"), 0);
        long leaseEpoch = longOf(map.get("lease_epoch"), 0L);
        boolean inputApplied = Boolean.TRUE.equals(map.get("input_applied"));
        return new RunCursor(v, runIdValue, attempt, leaseEpoch, nextValue, inputApplied);
    }

    public static void write(GraphState state, RunCursor cursor) {
        state.extra().put(EXTRA_KEY, cursor.toMap());
    }

    public static void clear(GraphState state) {
        if (state != null) {
            state.extra().remove(EXTRA_KEY);
        }
    }

    public static boolean present(GraphState state) {
        return state != null && state.extra().containsKey(EXTRA_KEY);
    }

    private static int intOf(Object value, int fallback) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        return fallback;
    }

    private static long longOf(Object value, long fallback) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        return fallback;
    }
}
