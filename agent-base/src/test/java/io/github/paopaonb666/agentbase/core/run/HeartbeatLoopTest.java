package io.github.paopaonb666.agentbase.core.run;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W2 T19 心跳分类：成功/0 行立即自弃/SQLException 短暂重试/本地临界才放弃。 */
class HeartbeatLoopTest {

    private static RunLease lease() {
        return new RunLease("run-1", "worker-1", 1, 1, null);
    }

    @Test
    void successRenewsAndKeepsAlive() {
        AtomicInteger lost = new AtomicInteger();
        HeartbeatLoop loop = new HeartbeatLoop(lease(), 60, 15, (l, s) -> true,
                lost::incrementAndGet, lost::incrementAndGet);
        assertEquals(HeartbeatLoop.TickResult.OK, loop.tick());
        assertFalse(loop.aborted());
        assertEquals(0, lost.get());
        loop.close();
    }

    @Test
    void zeroRowsImmediatelyAbortsAsLeaseLost() {
        AtomicInteger lost = new AtomicInteger();
        AtomicInteger unreachable = new AtomicInteger();
        HeartbeatLoop loop = new HeartbeatLoop(lease(), 60, 15, (l, s) -> false,
                lost::incrementAndGet, unreachable::incrementAndGet);
        assertEquals(HeartbeatLoop.TickResult.LOST, loop.tick());
        assertTrue(loop.aborted());
        assertEquals(1, lost.get());
        assertEquals(0, unreachable.get());
        assertEquals(HeartbeatLoop.TickResult.LOST, loop.tick());
        assertEquals(1, lost.get(), "已中止不再重复回调");
        loop.close();
    }

    @Test
    void sqlExceptionWithinGraceRetriesAndRecovers() {
        AtomicInteger lost = new AtomicInteger();
        AtomicInteger unreachable = new AtomicInteger();
        boolean[] fail = {true};
        HeartbeatLoop loop = new HeartbeatLoop(lease(), 60, 15, (l, s) -> {
            if (fail[0]) {
                throw new IllegalStateException("db down");
            }
            return true;
        }, lost::incrementAndGet, unreachable::incrementAndGet);
        assertEquals(HeartbeatLoop.TickResult.TRANSIENT, loop.tick());
        assertFalse(loop.aborted(), "租约未到临界不得自弃");
        assertEquals(0, lost.get());
        assertEquals(0, unreachable.get());
        fail[0] = false;
        assertEquals(HeartbeatLoop.TickResult.OK, loop.tick());
        assertFalse(loop.aborted());
        loop.close();
    }

    @Test
    void sqlExceptionPastLeaseCriticalAbortsAsUnreachable() {
        AtomicInteger lost = new AtomicInteger();
        AtomicInteger unreachable = new AtomicInteger();
        HeartbeatLoop loop = new HeartbeatLoop(lease(), 60, 15, (l, s) -> {
            throw new IllegalStateException("db down");
        }, lost::incrementAndGet, unreachable::incrementAndGet);
        loop.ageLastRenewalSeconds(60);
        assertEquals(HeartbeatLoop.TickResult.UNREACHABLE, loop.tick());
        assertTrue(loop.aborted());
        assertEquals(1, unreachable.get());
        assertEquals(0, lost.get());
        loop.close();
    }
}
