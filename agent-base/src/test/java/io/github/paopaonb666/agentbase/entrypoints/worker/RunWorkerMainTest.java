package io.github.paopaonb666.agentbase.entrypoints.worker;

import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.run.MemoryRunStore;
import io.github.paopaonb666.agentbase.core.run.RunStore;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W3/W6 RunWorkerMain：CLI 契约、启动/停机 hook、配置/运行失败与 runtime 关闭路径。 */
class RunWorkerMainTest {

    private static Settings settings(String queueUrl) {
        return Settings.load(Map.of(
                "ENV", "development",
                "LLM_API_KEY", "test",
                "CHECKPOINTER_BACKEND", "memory",
                "REDIS_ENABLED", "false",
                "RUN_QUEUE_URL", queueUrl), null);
    }

    @Test
    void helpReturnsZeroAndUnknownArgumentReturnsTwo() {
        assertEquals(0, RunWorkerMain.run(new String[]{"--help"}));
        assertEquals(0, RunWorkerMain.run(new String[]{"-h"}));
        assertEquals(2, RunWorkerMain.run(new String[]{"--bogus"}));
    }

    @Test
    void missingQueueUrlFailsFastWithConfigError() {
        // 宿主环境可能已注入 RUN_QUEUE_URL；这里仅在没有外部 RUN_QUEUE_URL 时断言。
        String env = System.getenv("RUN_QUEUE_URL");
        if (env == null || env.isBlank()) {
            assertEquals(2, RunWorkerMain.run(new String[0]));
        }
    }

    @Test
    void runWithSettingsStartsRegistersHookAndShutsDown() {
        Settings s = settings("amqp://guest:guest@127.0.0.1:1/%2F");
        RunStore store = new MemoryRunStore();
        AgentRuntime runtime = Mockito.mock(AgentRuntime.class);
        Mockito.when(runtime.runStore()).thenReturn(store);
        RunWorkerRuntime workerRuntime = Mockito.mock(RunWorkerRuntime.class);
        AtomicBoolean started = new AtomicBoolean();
        AtomicBoolean shutdown = new AtomicBoolean();
        Mockito.doAnswer(inv -> {
            started.set(true);
            return null;
        }).when(workerRuntime).start();
        Mockito.doAnswer(inv -> {
            shutdown.set(true);
            return null;
        }).when(workerRuntime).shutdown();
        Consumer<Thread> hooks = hook -> new Thread(() -> {
            try {
                Thread.sleep(30);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            hook.run();
        }).start();
        int code = RunWorkerMain.runWithSettings(s, () -> runtime,
                (st, rt, st2, svc, fin) -> workerRuntime, hooks);
        assertEquals(0, code);
        assertTrue(started.get());
        assertTrue(shutdown.get());
    }

    @Test
    void runWithSettingsHandlesStoreMissingAndFactoryFailures() {
        Settings s = settings("amqp://guest:guest@127.0.0.1:1/%2F");
        AgentRuntime runtime = Mockito.mock(AgentRuntime.class);
        Mockito.when(runtime.runStore()).thenReturn(null);
        assertEquals(1, RunWorkerMain.runWithSettings(s, () -> runtime,
                (a, b, c, d, e) -> null, hook -> { }));
        Mockito.verify(runtime).close();

        AgentRuntime runtime2 = Mockito.mock(AgentRuntime.class);
        RunStore store = new MemoryRunStore();
        Mockito.when(runtime2.runStore()).thenReturn(store);
        assertEquals(1, RunWorkerMain.runWithSettings(s, () -> runtime2,
                (a, b, c, d, e) -> {
                    throw new IllegalStateException("factory boom");
                }, hook -> { }));
        Mockito.verify(runtime2).close();

        assertEquals(1, RunWorkerMain.runWithSettings(s, () -> {
            throw new IllegalStateException("runtime boom");
        }, (a, b, c, d, e) -> null, hook -> { }));
    }

    @Test
    void runWithSettingsReturnsZeroWhenInterruptedBeforeStop() {
        Settings s = settings("amqp://guest:guest@127.0.0.1:1/%2F");
        AgentRuntime runtime = Mockito.mock(AgentRuntime.class);
        Mockito.when(runtime.runStore()).thenReturn(new MemoryRunStore());
        RunWorkerRuntime workerRuntime = Mockito.mock(RunWorkerRuntime.class);
        Thread.currentThread().interrupt();
        try {
            int code = RunWorkerMain.runWithSettings(s, () -> runtime,
                    (a, b, c, d, e) -> workerRuntime, hook -> { });
            assertEquals(0, code);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        Mockito.verify(workerRuntime).shutdown();
    }

    @Test
    void buildWorkerRuntimeWiresRelayAndMaintenanceAndStartFailureClosesRuntime() {
        Settings s = Settings.load(Map.of(
                "ENV", "development",
                "LLM_API_KEY", "test",
                "CHECKPOINTER_BACKEND", "memory",
                "MEMORY_ENABLED", "false",
                "REDIS_ENABLED", "false",
                "RUN_QUEUE_URL", "amqp://guest:guest@127.0.0.1:1/%2F",
                "RUN_WORKER_RELAY_ENABLED", "true",
                "RUN_WORKER_MAINTENANCE_ENABLED", "true",
                "RUN_REAPER_INTERVAL_SECONDS", "15"), null);
        AgentRuntime runtime = AgentRuntime.create(s);
        try {
            int code = RunWorkerMain.runWithSettings(s, () -> runtime,
                    RunWorkerMain::buildWorkerRuntime, hook -> { });
            assertEquals(1, code, "RabbitMQ 不可达时 start 失败应返回 1 并清理");
        } finally {
            runtime.close();
        }
    }
}
