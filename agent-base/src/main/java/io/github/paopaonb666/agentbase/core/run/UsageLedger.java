package io.github.paopaonb666.agentbase.core.run;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * 本次 run 已提交尝试的计量缓冲（v3 §7.4）：上限 500 条，超过丢弃最旧
 * 并累计 {@link #dropped()}；finish 事务成功提交后才由调用方 {@link #clear()}，
 * 失败重试可重复读取同一批记录。
 */
public final class UsageLedger {

    public static final int CAPACITY = 500;

    private final Deque<UsageRecordDraft> entries = new ArrayDeque<>();
    private long dropped;

    public synchronized void record(UsageRecordDraft draft) {
        if (draft == null) {
            return;
        }
        while (entries.size() >= CAPACITY) {
            entries.removeFirst();
            dropped++;
        }
        entries.addLast(draft);
    }

    public synchronized List<UsageRecordDraft> snapshot() {
        return List.copyOf(entries);
    }

    public synchronized void clear() {
        entries.clear();
    }

    public synchronized int size() {
        return entries.size();
    }

    public synchronized long dropped() {
        return dropped;
    }

    public synchronized int sumPromptTokens() {
        int sum = 0;
        for (UsageRecordDraft e : entries) {
            sum += e.promptTokens();
        }
        return sum;
    }

    public synchronized int sumCompletionTokens() {
        int sum = 0;
        for (UsageRecordDraft e : entries) {
            sum += e.completionTokens();
        }
        return sum;
    }

    public synchronized int count() {
        return entries.size();
    }

    /** 供测试/聚合使用的快照副本。 */
    public synchronized List<UsageRecordDraft> copy() {
        return new ArrayList<>(entries);
    }
}
