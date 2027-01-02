package io.github.paopaonb666.agentbase.core.approval;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public final class InMemoryApprovalStore implements ApprovalStore {

    private final Map<String, ApprovalRequest> byId = new LinkedHashMap<>();

    @Override
    public synchronized ApprovalRequest save(ApprovalRequest request) {
        byId.put(request.id(), request);
        return request;
    }

    @Override
    public synchronized Optional<ApprovalRequest> find(String id) {
        return Optional.ofNullable(byId.get(id));
    }

    @Override
    public synchronized Optional<ApprovalRequest> findByRunCall(String runId, String callId) {
        return byId.values().stream()
                .filter(r -> r.runId().equals(runId) && r.callId().equals(callId))
                .findFirst();
    }

    @Override
    public synchronized List<ApprovalRequest> listByRun(String runId) {
        List<ApprovalRequest> out = new ArrayList<>();
        for (ApprovalRequest r : byId.values()) {
            if (r.runId().equals(runId)) {
                out.add(r);
            }
        }
        return out;
    }

    @Override
    public synchronized List<ApprovalRequest> listPending() {
        List<ApprovalRequest> out = new ArrayList<>();
        for (ApprovalRequest r : byId.values()) {
            if (r.status() == ApprovalStatus.PENDING) {
                out.add(r);
            }
        }
        return out;
    }
}
