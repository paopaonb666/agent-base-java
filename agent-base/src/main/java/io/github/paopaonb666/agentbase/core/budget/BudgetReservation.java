package io.github.paopaonb666.agentbase.core.budget;

import java.time.Instant;

public record BudgetReservation(String id, String tenantId, String userId, String runId,
                                String callId, long estimatedMicros, Long actualMicros,
                                String status, Instant expiresAt) {
}
