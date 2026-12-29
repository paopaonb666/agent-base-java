package io.github.paopaonb666.agentbase.core.llm;

import io.github.paopaonb666.agentbase.core.run.UsageRecordDraft;

import java.util.function.Consumer;

/**
 * LLM 用量的上下文归属（W5 v2 §7.2）：run 节点/工具线程绑定
 * {@code source="run"} + {@code ledger::record} 汇入 finish 事务；后台
 * 任务（{@code memory_capture} / {@code compaction}）绑定显式
 * {@code source} 与真实 {@code user_id}；无上下文回落 {@code internal}。
 */
public final class UsageContext {

    public record Attribution(String runId, String userId, String module, String threadId,
                              String source, int attempt,
                              Consumer<UsageRecordDraft> runSink) {
    }

    private static final ThreadLocal<Attribution> CURRENT = new ThreadLocal<>();

    private UsageContext() {
    }

    public static Attribution current() {
        return CURRENT.get();
    }

    public static Attribution bind(Attribution attribution) {
        Attribution previous = CURRENT.get();
        if (attribution == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(attribution);
        }
        return previous;
    }

    public static void restore(Attribution previous) {
        if (previous == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(previous);
        }
    }

    public static void clear() {
        CURRENT.remove();
    }

    public static <T> T with(Attribution attribution, java.util.function.Supplier<T> body) {
        Attribution previous = bind(attribution);
        try {
            return body.get();
        } finally {
            restore(previous);
        }
    }

    public static void run(Attribution attribution, Runnable body) {
        with(attribution, () -> {
            body.run();
            return null;
        });
    }
}
