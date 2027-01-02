package io.github.paopaonb666.agentbase.core.budget;

import io.github.paopaonb666.agentbase.core.security.Identity;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** 成本预算服务：预占→结算/释放；ENFORCE 超限抛 BudgetExceededException，WARN 仅记录。 */
public final class BudgetService {

    private final BudgetPolicy policy;
    private final BudgetStore store;
    private final CostCalculator calculator;
    private final long defaultLimitMicros;

    public BudgetService() {
        this(BudgetPolicy.OFF, new InMemoryBudgetStore(), new CostCalculator(), 0);
    }

    public BudgetService(BudgetPolicy policy, BudgetStore store, CostCalculator calculator,
                         long defaultLimitMicros) {
        this.policy = policy == null ? BudgetPolicy.OFF : policy;
        this.store = store == null ? new InMemoryBudgetStore() : store;
        this.calculator = calculator == null ? new CostCalculator() : calculator;
        this.defaultLimitMicros = Math.max(0, defaultLimitMicros);
    }

    public BudgetPolicy policy() {
        return policy;
    }

    public CostCalculator calculator() {
        return calculator;
    }

    public Optional<BudgetStore.Usage> usage(Identity identity) {
        return store.current(identity.tenantId(), identity.userId(), Instant.now());
    }

    public void setLimit(Identity identity, long limitMicros) {
        store.putLimit(identity.tenantId(), identity.userId(), limitMicros);
    }

    public BudgetReservation reserve(Identity identity, String runId, String callId,
                                     long estimatedMicros) {
        if (policy == BudgetPolicy.OFF) {
            return new BudgetReservation("off", identity.tenantId(), identity.userId(), runId,
                    callId, 0, null, "OFF", Instant.now());
        }
        BudgetStore.Usage usage = store.current(identity.tenantId(), identity.userId(), Instant.now())
                .orElse(new BudgetStore.Usage(0, 0, defaultLimitMicros));
        long limit = usage.limitMicros() > 0 ? usage.limitMicros() : defaultLimitMicros;
        boolean ok = store.reserve(identity.tenantId(), identity.userId(), estimatedMicros, limit);
        if (!ok && policy == BudgetPolicy.ENFORCE) {
            throw new BudgetExceededException("budget exceeded: tenant=" + identity.tenantId()
                    + " user=" + identity.userId() + " limitMicros=" + limit
                    + " usedMicros=" + usage.usedMicros() + " reservedMicros=" + usage.reservedMicros());
        }
        return new BudgetReservation("res_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                identity.tenantId(), identity.userId(), runId, callId,
                ok ? estimatedMicros : 0, null, ok ? "RESERVED" : "WARN_OVER",
                Instant.now().plusSeconds(300));
    }

    public long settle(BudgetReservation reservation, int inputTokens, int outputTokens,
                       String provider, String model) {
        if (reservation == null || "off".equals(reservation.id())) {
            return 0;
        }
        long actual = calculator.micros(provider, model, inputTokens, outputTokens);
        store.settle(reservation.tenantId(), reservation.userId(), reservation.estimatedMicros(), actual);
        return actual;
    }

    public void release(BudgetReservation reservation) {
        if (reservation != null && !"off".equals(reservation.id()) && reservation.estimatedMicros() > 0) {
            store.release(reservation.tenantId(), reservation.userId(), reservation.estimatedMicros());
        }
    }
}
