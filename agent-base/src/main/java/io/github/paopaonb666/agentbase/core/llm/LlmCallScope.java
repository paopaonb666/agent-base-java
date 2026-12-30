package io.github.paopaonb666.agentbase.core.llm;

import java.util.function.Supplier;

/**
 * 当前线程的 LLM 调用观测作用域（W5）：{@code ResilientModelRuntime} 用它
 * 传递 fallback 候选下标（primary=0，第 i 个 fallback=i+1），并在包装层
 * 自行观测时抑制内层重复上报，避免同一次真实调用双计。
 */
public final class LlmCallScope {

    private record Scope(int fallbackIndex, boolean suppressInner) {
    }

    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();

    private LlmCallScope() {
    }

    public static int fallbackIndex() {
        Scope s = CURRENT.get();
        return s == null ? 0 : s.fallbackIndex();
    }

    public static boolean innerSuppressed() {
        Scope s = CURRENT.get();
        return s != null && s.suppressInner();
    }

    public static <T> T call(int fallbackIndex, boolean suppressInner, Supplier<T> body) {
        Scope previous = CURRENT.get();
        CURRENT.set(new Scope(Math.max(0, fallbackIndex), suppressInner));
        try {
            return body.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    public static void run(int fallbackIndex, boolean suppressInner, Runnable body) {
        call(fallbackIndex, suppressInner, () -> {
            body.run();
            return null;
        });
    }
}
