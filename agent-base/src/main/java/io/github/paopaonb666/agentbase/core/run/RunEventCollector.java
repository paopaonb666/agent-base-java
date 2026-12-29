package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.graph.EventSink;
import io.github.paopaonb666.agentbase.extensions.events.Events;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * 节点级事件 tee（v3 §3.1）：
 * <ul>
 *   <li>Live tap：每个事件立即回调（可空），不写库、无 seq；</li>
 *   <li>Commit buffer：按到达顺序缓冲，drain 时仅合并<b>连续</b> delta 段
 *       （位置=首帧位置），step 去重（同节点同状态只留首见），其余原序。</li>
 * </ul>
 */
public final class RunEventCollector implements EventSink {

    private final EventSink liveTap;
    private final BooleanSupplier cancelledSupplier;
    private final List<Object> buffer = new ArrayList<>();

    public RunEventCollector(EventSink liveTap, BooleanSupplier cancelledSupplier) {
        this.liveTap = liveTap;
        this.cancelledSupplier = cancelledSupplier == null ? () -> false : cancelledSupplier;
    }

    public RunEventCollector(EventSink liveTap) {
        this(liveTap, null);
    }

    @Override
    public synchronized void accept(Object event) {
        if (event == null) {
            return;
        }
        if (liveTap != null && !liveTap.cancelled()) {
            liveTap.accept(event);
        }
        buffer.add(event);
    }

    /** 只走 live tap，不进提交缓冲（steer 注入等事务内事件用）。 */
    public void liveOnly(Object event) {
        if (event != null && liveTap != null && !liveTap.cancelled()) {
            liveTap.accept(event);
        }
    }

    @Override
    public boolean cancelled() {
        return cancelledSupplier.getAsBoolean() || (liveTap != null && liveTap.cancelled());
    }

    public synchronized boolean isEmpty() {
        return buffer.isEmpty();
    }

    public synchronized int bufferedCount() {
        return buffer.size();
    }

    public synchronized void clear() {
        buffer.clear();
    }

    /** 取出并清空提交缓冲（已合并连续 delta、step 去重）。 */
    public synchronized List<Object> drainEvents() {
        if (buffer.isEmpty()) {
            return List.of();
        }
        List<Object> merged = new ArrayList<>(buffer.size());
        Set<String> seenSteps = new HashSet<>();
        int lastDeltaIndex = -1;
        for (Object event : buffer) {
            if (event instanceof Events.DeltaEvent delta) {
                if (lastDeltaIndex == merged.size() - 1) {
                    Events.DeltaEvent previous = (Events.DeltaEvent) merged.get(lastDeltaIndex);
                    merged.set(lastDeltaIndex, new Events.DeltaEvent(previous.content() + delta.content()));
                } else {
                    merged.add(delta);
                    lastDeltaIndex = merged.size() - 1;
                }
                continue;
            }
            lastDeltaIndex = -1;
            if (event instanceof Events.StepEvent step) {
                String key = step.name() + "|" + step.status();
                if (!seenSteps.add(key)) {
                    continue;
                }
            }
            merged.add(event);
        }
        buffer.clear();
        return List.copyOf(merged);
    }

    /** 取出并清空提交缓冲，转为持久化事件草稿。 */
    public List<RunEventDraft> drainDrafts() {
        List<Object> events = drainEvents();
        if (events.isEmpty()) {
            return List.of();
        }
        List<RunEventDraft> drafts = new ArrayList<>(events.size());
        for (Object event : events) {
            drafts.add(new RunEventDraft(Events.typeOf(event), Events.dataJson(event)));
        }
        return List.copyOf(drafts);
    }
}
