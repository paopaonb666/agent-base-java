package io.github.paopaonb666.agentbase.core.budget;

import java.time.Instant;
import java.util.Optional;

public interface BudgetStore {

    record Usage(long usedMicros, long reservedMicros, long limitMicros) {}

    Optional<Usage> current(String tenantId, String userId, Instant now);

    boolean reserve(String tenantId, String userId, long micros, long limitMicros);

    void settle(String tenantId, String userId, long reservedMicros, long actualMicros);

    void release(String tenantId, String userId, long reservedMicros);

    void putLimit(String tenantId, String userId, long limitMicros);
}
