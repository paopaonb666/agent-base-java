package io.github.paopaonb666.agentbase.core.approval;

import java.util.List;
import java.util.Optional;

public interface ApprovalStore {

    ApprovalRequest save(ApprovalRequest request);

    Optional<ApprovalRequest> find(String id);

    Optional<ApprovalRequest> findByRunCall(String runId, String callId);

    List<ApprovalRequest> listByRun(String runId);

    List<ApprovalRequest> listPending();
}
