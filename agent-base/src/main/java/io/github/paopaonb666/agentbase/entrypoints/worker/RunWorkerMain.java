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
        AgentRuntime runtime = null;
        RunWorkerRuntime workerRuntime = null;
        try {
            runtime = AgentRuntime.create(settings);
            RunStore store = runtime.runStore();
            if (store == null) {
                System.err.println("error: run store unavailable (check CHECKPOINTER_BACKEND)");
                return 1;
            }
            RunService service = new RunService(store, settings);
            final AgentRuntime runtimeRef = runtime;
            RunFinalizer finalizer = new RunFinalizer(store, null,
                    run -> io.github.paopaonb666.agentbase.extensions.taskqueue.TaskHandlers
                            .dispatchCapture(runtimeRef, run), null);
            RunExecutor executor = new RunExecutor(store, service, settings, finalizer);
            String instanceId = "run-worker-" + UUID.randomUUID();
            RunWorker worker = new RunWorker(settings, runtime, service, executor,
                    run -> store.findRunInput(run.runId())
                            .map(io.github.paopaonb666.agentbase.core.run.RunInput::toGraphState)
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
            workerRuntime = new RunWorkerRuntime(settings, runtime, worker, consumer, relay,
                    maintenance);
            workerRuntime.start();
            RunWorkerRuntime finalRuntime = workerRuntime;
            CountDownLatch stopped = new CountDownLatch(1);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    finalRuntime.shutdown();
                } finally {
                    stopped.countDown();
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
            if (workerRuntime != null) {
                workerRuntime.shutdown();
            } else if (runtime != null) {
                runtime.close();
            }
        }
    }
}
