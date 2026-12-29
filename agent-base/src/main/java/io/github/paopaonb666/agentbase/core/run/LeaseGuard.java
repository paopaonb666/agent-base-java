package io.github.paopaonb666.agentbase.core.run;

/**
 * 工具调用前租约栅栏（W2 v3 §6.2）：失败抛 {@link RunLeaseLostException}。
 * 通过 {@link #bind(LeaseGuard)} 绑定到当前执行线程，ToolPool 子线程捕获
 * 后仍可在真正发出工具请求前校验。
 */
@FunctionalInterface
public interface LeaseGuard {

    void assertHeld();

    ThreadLocal<LeaseGuard> CURRENT = new ThreadLocal<>();

    static LeaseGuard noop() {
        return () -> { };
    }

    static void bind(LeaseGuard guard) {
        if (guard == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(guard);
        }
    }

    static void unbind() {
        CURRENT.remove();
    }

    static LeaseGuard current() {
        return CURRENT.get();
    }
}
