package io.github.paopaonb666.agentbase.core.run;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClusterCoordinatorTest {

    @Test
    void tryAcquireRespectsOwnershipAndRelease() {
        ClusterCoordinator coordinator = new ClusterCoordinator();
        assertTrue(coordinator.tryAcquire("maintenance", "node-a", 5));
        assertTrue(coordinator.tryAcquire("maintenance", "node-a", 5));
        assertFalse(coordinator.tryAcquire("maintenance", "node-b", 5));
        coordinator.release("maintenance", "node-b");
        assertTrue(coordinator.isLeader("maintenance", "node-a"));
        coordinator.release("maintenance", "node-a");
        assertFalse(coordinator.isLeader("maintenance", "node-a"));
        assertTrue(coordinator.tryAcquire("maintenance", "node-b", 5));
        assertTrue(coordinator.isLeader("maintenance", "node-b"));
    }

    @Test
    void isLeaderReturnsFalseForOtherOwnerAndMissingRole() {
        ClusterCoordinator coordinator = new ClusterCoordinator();
        assertFalse(coordinator.isLeader("relay", "node-a"));
        assertTrue(coordinator.tryAcquire("relay", "node-a", 5));
        assertFalse(coordinator.isLeader("relay", "node-b"));
        assertFalse(coordinator.isLeader("other", "node-a"));
        coordinator.release("relay", "node-b");
        assertTrue(coordinator.isLeader("relay", "node-a"));
    }

    @Test
    void zeroTtlStillAcquiresForAtLeastOneSecond() {
        ClusterCoordinator coordinator = new ClusterCoordinator();
        assertTrue(coordinator.tryAcquire("relay", "node-a", 0));
        assertTrue(coordinator.isLeader("relay", "node-a"));
        assertFalse(coordinator.tryAcquire("relay", "node-b", 1));
    }

    @Test
    void expiredLeaseCanBeTakenOver() throws Exception {
        ClusterCoordinator coordinator = new ClusterCoordinator();
        assertTrue(coordinator.tryAcquire("maintenance", "node-a", 1));
        Thread.sleep(1_100);
        assertFalse(coordinator.isLeader("maintenance", "node-a"));
        assertTrue(coordinator.tryAcquire("maintenance", "node-b", 5));
        assertTrue(coordinator.isLeader("maintenance", "node-b"));
    }
}
