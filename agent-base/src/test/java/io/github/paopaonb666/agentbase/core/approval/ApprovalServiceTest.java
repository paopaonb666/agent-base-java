package io.github.paopaonb666.agentbase.core.approval;

import io.github.paopaonb666.agentbase.core.security.Identity;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P1-2 审批状态机：拒绝/超时/重复决定/跨用户与跨租户隔离。 */
class ApprovalServiceTest {

    private static Identity identity(String tenant, String user, String... roles) {
        return new Identity(tenant, user, Set.of(roles), Set.of(), "api_key");
    }

    @Test
    void rejectIsTerminalAndDuplicateDecisionRejected() {
        ApprovalService service = new ApprovalService(null, Duration.ofSeconds(60));
        Identity owner = identity("t1", "u1", "user");
        var req = service.request(owner, "chat:th1", "run1", "call1", "deploy_prod", "{}");
        var rejected = service.decide(req.id(), owner, ApprovalStatus.REJECTED, "no");
        assertEquals(ApprovalStatus.REJECTED, rejected.status());
        assertEquals("u1", rejected.decidedBy());
        assertTrue(service.findApproved("run1", "call1").isEmpty());
        assertThrows(IllegalStateException.class,
                () -> service.decide(req.id(), owner, ApprovalStatus.APPROVED, "late"));
    }

    @Test
    void expiredRequestTransitionsToExpiredAndCannotBeApproved() throws Exception {
        ApprovalService service = new ApprovalService(null, Duration.ofMillis(5));
        Identity owner = identity("t1", "u1", "user");
        var req = service.request(owner, "chat:th2", "run2", "call2", "deploy_prod", "{}");
        Thread.sleep(20);
        var decided = service.decide(req.id(), owner, ApprovalStatus.APPROVED, "too late");
        assertEquals(ApprovalStatus.EXPIRED, decided.status());
        assertTrue(service.findApproved("run2", "call2").isEmpty());
        assertTrue(service.findApprovedByTool("run2", "deploy_prod").isEmpty());
        assertTrue(service.expirePending().isEmpty());
        assertThrows(IllegalStateException.class,
                () -> service.decide(req.id(), owner, ApprovalStatus.APPROVED, "again"));
    }

    @Test
    void crossUserAndCrossTenantDecisionsAreRejected() {
        ApprovalService service = new ApprovalService(null, Duration.ofSeconds(60));
        Identity owner = identity("t1", "u1", "user");
        Identity otherUser = identity("t1", "u2", "user");
        Identity otherTenantAdmin = identity("t2", "u1", "admin");
        var req = service.request(owner, "chat:th3", "run3", "call3", "deploy_prod", "{}");

        assertThrows(SecurityException.class,
                () -> service.decide(req.id(), otherUser, ApprovalStatus.APPROVED, "cross-user"));
        assertThrows(SecurityException.class,
                () -> service.decide(req.id(), otherTenantAdmin, ApprovalStatus.APPROVED, "cross-tenant"));
        assertEquals(ApprovalStatus.PENDING, service.findByRunCall("run3", "call3").orElseThrow().status());

        Identity sameTenantAdmin = identity("t1", "admin", "admin");
        var approved = service.decide(req.id(), sameTenantAdmin, ApprovalStatus.APPROVED, "admin ok");
        assertEquals(ApprovalStatus.APPROVED, approved.status());
        assertEquals("admin", approved.decidedBy());
        assertTrue(service.findApproved("run3", "call3").isPresent());
    }

    @Test
    void requestHashesArgsAndKeepsPreviewBounded() {
        ApprovalService service = new ApprovalService(null, Duration.ofSeconds(60));
        Identity owner = identity("t1", "u1", "user");
        String longArgs = "{\"q\":\"" + "x".repeat(1000) + "\"}";
        var req = service.request(owner, "chat:th4", "run4", "call4", "web_search", longArgs);
        assertTrue(req.argsPreview().length() <= 500);
        assertFalse(req.argsHash().isBlank());
        assertEquals(64, req.argsHash().length());
    }
}
