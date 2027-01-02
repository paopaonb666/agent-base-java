package io.github.paopaonb666.agentbase.core.tools;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** 工具韧性：幂等工具重试、连续失败黑名单与全局滚动失败预算。 */
public final class ToolResilience {

    private final boolean retryEnabled;
    private final int maxAttempts;
    private final double backoffBaseSeconds;
    private final double backoffCapSeconds;
    private final boolean retryOnTimeout;
    private final int blacklistThreshold;
    private final double blacklistCooldownSeconds;
    private final double blacklistMaxCooldownSeconds;
    private final int globalFailureBudget;
    private final long globalFailureWindowMillis;
    private final Map<String, FailureState> failures = new ConcurrentHashMap<>();
    private final java.util.ArrayDeque<Long> globalFailureTimes = new java.util.ArrayDeque<>();
    private final ThreadLocal<Integer> lastAttempts = new ThreadLocal<>();

    private static final class FailureState {
        int consecutive;
        long blockedUntilMillis;
    }

    public ToolResilience(boolean retryEnabled, int maxAttempts, double backoffBaseSeconds,
                          double backoffCapSeconds, boolean retryOnTimeout,
                          int blacklistThreshold, double blacklistCooldownSeconds,
                          double blacklistMaxCooldownSeconds, int globalFailureBudget) {
        this(retryEnabled, maxAttempts, backoffBaseSeconds, backoffCapSeconds, retryOnTimeout,
                blacklistThreshold, blacklistCooldownSeconds, blacklistMaxCooldownSeconds,
                globalFailureBudget, 60.0);
    }

    public ToolResilience(boolean retryEnabled, int maxAttempts, double backoffBaseSeconds,
                          double backoffCapSeconds, boolean retryOnTimeout,
                          int blacklistThreshold, double blacklistCooldownSeconds,
                          double blacklistMaxCooldownSeconds, int globalFailureBudget,
                          double globalFailureWindowSeconds) {
        this.globalFailureWindowMillis = (long) (Math.max(1.0, globalFailureWindowSeconds) * 1000);
        this.retryEnabled = retryEnabled;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.backoffBaseSeconds = Math.max(0, backoffBaseSeconds);
        this.backoffCapSeconds = Math.max(backoffBaseSeconds, backoffCapSeconds);
        this.retryOnTimeout = retryOnTimeout;
        this.blacklistThreshold = blacklistThreshold;
        this.blacklistCooldownSeconds = blacklistCooldownSeconds;
        this.blacklistMaxCooldownSeconds = blacklistMaxCooldownSeconds;
        this.globalFailureBudget = globalFailureBudget;
    }

    public boolean blacklisted(String toolName) {
        FailureState s = failures.get(toolName);
        return s != null && s.blockedUntilMillis > System.currentTimeMillis();
    }

    public int consecutiveFailures(String toolName) {
        FailureState s = failures.get(toolName);
        return s == null ? 0 : s.consecutive;
    }

    public String execute(String toolName, boolean idempotent, Supplier<String> action) {
        if (blacklisted(toolName)) {
            return "tool '" + toolName + "' temporarily blacklisted after repeated failures";
        }
        int attempts = retryEnabled && idempotent ? maxAttempts : 1;
        RuntimeException last = null;
        int tried = 0;
        for (int i = 0; i < attempts; i++) {
            tried++;
            try {
                String result = action.get();
                lastAttempts.set(tried);
                success(toolName);
                return result;
            } catch (RuntimeException e) {
                last = e;
                if (!isRetryable(e) || i == attempts - 1) {
                    break;
                }
                sleep(backoff(i));
            }
        }
        lastAttempts.set(tried);
        failure(toolName);
        throw last == null ? new IllegalStateException("tool failed") : last;
    }

    public void recordFailure(String toolName) {
        failure(toolName);
    }

    private boolean isRetryable(RuntimeException e) {
        if (e instanceof io.github.paopaonb666.agentbase.core.graph.PauseForApprovalException
                || e instanceof io.github.paopaonb666.agentbase.core.run.RunLeaseLostException) {
            return false;
        }
        if (e instanceof ToolPool.ToolTimeoutError) {
            return retryOnTimeout;
        }
        return true;
    }

    private void success(String toolName) {
        failures.remove(toolName);
    }

    private void failure(String toolName) {
        FailureState s = failures.computeIfAbsent(toolName, k -> new FailureState());
        synchronized (s) {
            s.consecutive++;
            if (blacklistThreshold > 0 && s.consecutive >= blacklistThreshold) {
                double cooldown = Math.min(blacklistMaxCooldownSeconds,
                        blacklistCooldownSeconds * Math.pow(2, s.consecutive - blacklistThreshold));
                s.blockedUntilMillis = System.currentTimeMillis() + (long) (cooldown * 1000);
            }
        }
        synchronized (globalFailureTimes) {
            long now = System.currentTimeMillis();
            globalFailureTimes.addLast(now);
            pruneGlobalFailures(now);
        }
    }

    private void pruneGlobalFailures(long now) {
        while (!globalFailureTimes.isEmpty()
                && now - globalFailureTimes.peekFirst() > globalFailureWindowMillis) {
            globalFailureTimes.removeFirst();
        }
    }

    public boolean globalBudgetExceeded() {
        if (globalFailureBudget <= 0) {
            return false;
        }
        synchronized (globalFailureTimes) {
            pruneGlobalFailures(System.currentTimeMillis());
            return globalFailureTimes.size() >= globalFailureBudget;
        }
    }

    public int globalFailureCount() {
        synchronized (globalFailureTimes) {
            pruneGlobalFailures(System.currentTimeMillis());
            return globalFailureTimes.size();
        }
    }

    public int lastAttempts() {
        Integer value = lastAttempts.get();
        return value == null ? 1 : value;
    }

    public void resetGlobalBudget() {
        synchronized (globalFailureTimes) {
            globalFailureTimes.clear();
        }
    }

    private double backoff(int attempt) {
        return Math.min(backoffCapSeconds, backoffBaseSeconds * Math.pow(2, attempt));
    }

    private static void sleep(double seconds) {
        try {
            Thread.sleep((long) (seconds * 1000));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
