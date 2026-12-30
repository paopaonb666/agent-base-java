package io.github.paopaonb666.agentbase.entrypoints.worker;

import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.run.RunExecutor;
import io.github.paopaonb666.agentbase.core.run.RunFinalizer;
import io.github.paopaonb666.agentbase.core.run.RunMaintenance;
import io.github.paopaonb666.agentbase.core.run.RunOutboxRelay;
import io.github.paopaonb666.agentbase.core.run.RunService;
import io.github.paopaonb666.agentbase.core.run.RunStore;
import io.github.paopaonb666.agentbase.extensions.runqueue.RunQueueConsumer;
import io.github.paopaonb666.agentbase.extensions.runqueue.RunQueuePublisher;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;

/**
 * 独立 Run worker 主类（W3 v3 §6.3）：consumer + relay + maintenance 三合一。
 * 连接参数读 {@code RUN_*}（queue 模式要求 {@code RUN_QUEUE_URL} 非空）；
 * 收到 SIGTERM 时 shutdown hook 执行 drain（{@code RUN_DRAIN_TIMEOUT_SECONDS}），
 * 在途 run 先等待完成，超时则优雅让出 attempt-1 + 新 dispatch_seq 后退出。
 */
public final class RunWorkerMain {

    private RunWorkerMain() {
    }

    public static void main(String[] args) {
        System.exit(run(args));
    }

    public static int run(String[] args) {
        for (String arg : args) {
            if ("--help".equals(arg) || "-h".equals(arg)) {
                System.out.println("""
                        usage: agent-base-run-worker [-h]

                        Consume agent-base runs from RabbitMQ (RUN_QUEUE_URL) and run
                        relay + maintenance roles (RUN_WORKER_RELAY_ENABLED /
                        RUN_WORKER_MAINTENANCE_ENABLED).
                        """);
                return 0;
            }
            System.err.println("unrecognized arguments: " + arg);
            return 2;
        }
        Settings settings;
        try {
            settings = Settings.load(Map.of());
        } catch (Settings.SettingsError e) {
            System.err.println("configuration error: " + e.getMessage());
            return 2;
        }
        if (settings.run.queueUrl.value().isBlank()) {
            System.err.println("configuration error: RUN_QUEUE_URL must be set for run worker");
            return 2;
        }
        return runWithSettings(settings, () -> AgentRuntime.create(settings), RunWorkerMain::buildWorkerRuntime,
                Runtime.getRuntime()::addShutdownHook);
    }

    @FunctionalInterface
    interface WorkerRuntimeFactory {
        RunWorkerRuntime create(Settings settings, AgentRuntime runtime, RunStore store,
                                RunService service, RunFinalizer finalizer);
    }

    /** 可测主流程：配置解析后由工厂构造 runtime/workerRuntime，并注册 shutdown hook 等待停机。 */
    static int runWithSettings(Settings settings,
                               java.util.function.Supplier<AgentRuntime> runtimeFactory,
                               WorkerRuntimeFactory workerRuntimeFactory,
                               java.util.function.Consumer<Thread> hookRegistrar) {
        AgentRuntime runtime = null;
        RunWorkerRuntime workerRuntime = null;
        io.github.paopaonb666.agentbase.core.storage.MySqlPools.ShutdownGate mysqlGate =
                io.github.paopaonb666.agentbase.core.storage.MySqlPools.expectGracefulShutdown();
        try {
            runtime = runtimeFactory.get();
            RunStore store = runtime.runStore();
            if (store == null) {
                System.err.println("error: run store unavailable (check CHECKPOINTER_BACKEND)");
                return 1;
            }
            RunService service = new RunService(store, settings);
            final AgentRuntime runtimeRef = runtime;
            RunFinalizer finalizer = new RunFinalizer(store,
                    io.github.paopaonb666.agentbase.core.run.RunTreeTails.writer(runtimeRef, settings),
                    run -> io.github.paopaonb666.agentbase.extensions.taskqueue.TaskHandlers
                            .dispatchCapture(runtimeRef, run), null);
            workerRuntime = workerRuntimeFactory.create(settings, runtime, store, service, finalizer);
            workerRuntime.start();
            RunWorkerRuntime finalRuntime = workerRuntime;
            CountDownLatch stopped = new CountDownLatch(1);
            hookRegistrar.accept(new Thread(() -> {
                try {
                    finalRuntime.shutdown();
                } finally {
                    stopped.countDown();
                    mysqlGate.close();
                }
            }, "run-worker-shutdown"));
            stopped.await();
            return 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        } catch (Exception e) {
            System.err.println("error: run worker stopped (" + e.getClass().getSimpleName()
                    + "): " + e.getMessage());
            return 1;
        } finally {
            mysqlGate.close();
            if (workerRuntime != null) {
                workerRuntime.shutdown();
            } else if (runtime != null) {
                runtime.close();
            }
        }
    }

    static RunWorkerRuntime buildWorkerRuntime(Settings settings, AgentRuntime runtime,
                                               RunStore store, RunService service,
                                               RunFinalizer finalizer) {
        RunExecutor executor = new RunExecutor(store, service, settings, finalizer);
        String instanceId = "run-worker-" + UUID.randomUUID();
        RunWorker worker = new RunWorker(settings, runtime, service, executor,
                run -> store.findRunInput(run.runId())
                        .map(input -> io.github.paopaonb666.agentbase.entrypoints.server.routes
                                .RunInputs.build(runtime, run, input))
                        .orElseGet(GraphState::new), instanceId);
        RunQueuePublisher publisher = settings.run.workerRelayEnabled
                ? new RunQueuePublisher(settings.run) : null;
        RunOutboxRelay relay = publisher == null ? null
                : new RunOutboxRelay(store, publisher, instanceId + "-relay", 50);
        RunMaintenance maintenance = settings.run.workerMaintenanceEnabled
                ? new RunMaintenance(store, service, finalizer, settings,
                settings.run.autoTakeover)
                : null;
        RunQueueConsumer consumer = new RunQueueConsumer(settings.run, worker::handleRun);
        return new RunWorkerRuntime(settings, runtime, worker, consumer, relay, maintenance);
    }
}
