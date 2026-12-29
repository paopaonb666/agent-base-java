package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.config.Settings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** W3 RunRelayRunner：后台循环容错、幂等 start、close 中断并关闭资源（异常吞掉）。 */
class RunRelayRunnerTest {

    @AfterEach
    void tearDown() {
        RunHealth.reset();
    }

    @Test
    void loopSurvivesRelayFailuresAndClosesResourceOnShutdown() throws Exception {
        RunOutboxRelay relay = Mockito.mock(RunOutboxRelay.class);
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch called = new CountDownLatch(1);
        Mockito.when(relay.relayOnce()).thenAnswer(inv -> {
            calls.incrementAndGet();
            called.countDown();
            throw new IllegalStateException("relay boom");
        });
        AtomicBoolean closed = new AtomicBoolean();
        AutoCloseable resource = () -> {
            closed.set(true);
            throw new IllegalStateException("close boom");
        };
        RunRelayRunner runner = new RunRelayRunner(relay, 50L, resource);
        runner.start();
        runner.start();
        assertTrue(called.await(3, TimeUnit.SECONDS));
        long deadline = System.currentTimeMillis() + 3000;
        while (calls.get() < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(calls.get() >= 2, "循环应在异常后继续下一轮");
        runner.close();
        runner.close();
        assertTrue(closed.get());
    }

    @Test
    void defaultResourceAndInterruptedCloseAreTolerated() {
        RunOutboxRelay relay = Mockito.mock(RunOutboxRelay.class);
        RunRelayRunner runner = new RunRelayRunner(relay, 100L);
        runner.close();
        RunRelayRunner active = new RunRelayRunner(relay, 100L);
        active.start();
        active.close();
    }
}
