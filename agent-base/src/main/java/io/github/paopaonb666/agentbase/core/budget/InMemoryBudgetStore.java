package io.github.paopaonb666.agentbase.core.budget;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

public final class InMemoryBudgetStore implements BudgetStore {

    private static final class State {
        long limit;
        long used;
        long reserved;
    }

    private final Map<String, State> states = new ConcurrentHashMap<>();

    private static String key(String tenantId, String userId) {
        return (tenantId == null ? "default" : tenantId) + "\n" + (userId == null ? "" : userId);
    }

    @Override
    public Optional<Usage> current(String tenantId, String userId, Instant now) {
        State s = states.get(key(tenantId, userId));
        if (s == null) {
            return Optional.empty();
        }
        synchronized (s) {
            return Optional.of(new Usage(s.used, s.reserved, s.limit));
        }
    }

    @Override
    public boolean reserve(String tenantId, String userId, long micros, long limitMicros) {
        State s = states.computeIfAbsent(key(tenantId, userId), k -> new State());
        synchronized (s) {
            if (limitMicros >= 0) {
                s.limit = limitMicros;
            }
            if (s.limit > 0 && s.used + s.reserved + micros > s.limit) {
                return false;
            }
            s.reserved += micros;
            return true;
        }
    }

    @Override
    public void settle(String tenantId, String userId, long reservedMicros, long actualMicros) {
        State s = states.computeIfAbsent(key(tenantId, userId), k -> new State());
        synchronized (s) {
            s.reserved = Math.max(0, s.reserved - reservedMicros);
            s.used += actualMicros;
        }
    }

    @Override
    public void release(String tenantId, String userId, long reservedMicros) {
        State s = states.computeIfAbsent(key(tenantId, userId), k -> new State());
        synchronized (s) {
            s.reserved = Math.max(0, s.reserved - reservedMicros);
        }
    }

    @Override
    public void putLimit(String tenantId, String userId, long limitMicros) {
        State s = states.computeIfAbsent(key(tenantId, userId), k -> new State());
        synchronized (s) {
            s.limit = limitMicros;
        }
    }
}
