package io.github.paopaonb666.agentbase.core.run;

import java.util.Locale;
import java.util.Set;

/**
 * Run 状态机（0.6.0 W1，v2 §3.1）：8 状态封闭集。
 *
 * <p>{@code isTerminal = {succeeded, failed, cancelled, resumed}}；
 * {@code occupying = {queued, running, paused, interrupted}}（占线程，
 * 参与 I1 线程独占与用户配额计数）。合法迁移表是封闭的，其余一律抛
 * {@link RunStateError}。
 */
public enum RunStatus {
    QUEUED, RUNNING, PAUSED, INTERRUPTED, SUCCEEDED, FAILED, CANCELLED, RESUMED;

    public static final Set<RunStatus> TERMINAL =
            Set.of(SUCCEEDED, FAILED, CANCELLED, RESUMED);
    public static final Set<RunStatus> OCCUPYING =
            Set.of(QUEUED, RUNNING, PAUSED, INTERRUPTED);

    /** wire 值：枚举名小写（succeeded/failed/...）。 */
    public String wire() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static RunStatus fromWire(String wire) {
        if (wire == null) {
            throw new IllegalArgumentException("run status 不能为空");
        }
        try {
            return RunStatus.valueOf(wire.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("未知 run status: " + wire, e);
        }
    }

    public boolean isTerminal() {
        return TERMINAL.contains(this);
    }

    public boolean isOccupying() {
        return OCCUPYING.contains(this);
    }

    /** 合法迁移封闭表（v2 §3.1）；自身到自身不算状态迁移。 */
    public boolean canTransitionTo(RunStatus next) {
        if (next == null) {
            return false;
        }
        return switch (this) {
            case QUEUED -> next == RUNNING || next == CANCELLED || next == FAILED;
            case RUNNING -> next == SUCCEEDED || next == FAILED || next == CANCELLED
                    || next == PAUSED || next == QUEUED || next == INTERRUPTED;
            case PAUSED -> next == RESUMED || next == CANCELLED;
            case INTERRUPTED -> next == QUEUED || next == CANCELLED || next == FAILED;
            case SUCCEEDED, FAILED, CANCELLED, RESUMED -> false;
        };
    }

    public void assertTransitionTo(RunStatus next) {
        if (!canTransitionTo(next)) {
            throw new RunStateError("非法 run 状态迁移: " + wire() + " -> "
                    + (next == null ? "null" : next.wire()));
        }
    }
}
