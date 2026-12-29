package io.github.paopaonb666.agentbase.entrypoints.worker;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.extensions.taskqueue.TaskHandlers;
import io.github.paopaonb666.agentbase.extensions.taskqueue.TaskQueue;
import io.github.paopaonb666.agentbase.extensions.taskqueue.TaskQueueError;
import io.github.paopaonb666.agentbase.extensions.taskqueue.TaskWorker;

/**
 * 独立任务 worker 主类（WP3 条目 59；D1=A 内嵌 worker 的分离部署形态）。
 *
 * <p>用法：{@code TaskWorkerMain [--once N] [--queues q1,q2] [--help]}。
 * 连接参数读 {@code TASK_QUEUE_*}；不看 {@code TASK_QUEUE_ENABLED}（独立
 * worker 本来就独立于 API 进程是否开启入队）。
 */
public final class TaskWorkerMain {

    private TaskWorkerMain() {}

    public static void main(String[] args) {
        System.exit(run(args));
    }

    public static int run(String[] args) {
        Integer once = null;
        List<String> queues = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--help", "-h" -> {
                    System.out.println("""
                            usage: agent-base-worker [-h] [--once N] [--queues Q1,Q2]

                            Consume agent-base tasks from RabbitMQ.
                            """);
                    return 0;
                }
                case "--once" -> {
                    if (i + 1 >= args.length) {
                        System.err.println("argument --once: expected one argument");
                        return 2;
                    }
                    try {
                        once = Integer.parseInt(args[++i]);
                    } catch (NumberFormatException e) {
                        System.err.println("argument --once: expected a positive integer");
                        return 2;
                    }
                    if (once < 1) {
                        System.err.println("argument --once: expected a positive integer");
                        return 2;
                    }
                }
                case "--queues" -> {
                    if (i + 1 >= args.length) {
                        System.err.println("argument --queues: expected one argument");
                        return 2;
                    }
                    queues = new ArrayList<>();
                    for (String part : args[++i].split(",")) {
                        if (!part.strip().isEmpty()) {
                            queues.add(part.strip());
                        }
                    }
                }
                default -> {
                    System.err.println("unrecognized arguments: " + args[i]);
                    return 2;
                }
            }
        }
        Settings settings;
        try {
            settings = Settings.load(Map.of());
        } catch (Settings.SettingsError e) {
            System.err.println("configuration error: " + e.getMessage());
            return 2;
        }
        AgentRuntime runtime = null;
        TaskQueue queue = null;
        TaskWorker worker = null;
        try {
            runtime = AgentRuntime.create(settings);
            queue = new TaskQueue(settings.taskQueue);
            worker = new TaskWorker(settings.taskQueue, queue, runtime.threadIndex(),
                    TaskHandlers.build(runtime), queues);
            if (once != null) {
                worker.setOnceLimit(once);
            }
            worker.start();
            if (once != null) {
                long deadline = System.currentTimeMillis() + (long) (settings.taskQueue.taskTimeoutSeconds * 1000.0);
                while (worker.isRunning() && System.currentTimeMillis() < deadline) {
                    Thread.sleep(50);
                }
            } else {
                Thread.currentThread().join();
            }
            return 0;
        } catch (TaskQueueError e) {
            System.err.println("error: " + e.getMessage());
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        } catch (Exception e) {
            System.err.println("error: worker stopped (" + e.getClass().getSimpleName()
                    + "); is RabbitMQ reachable at " + TaskQueue.endpoint(settings.taskQueue) + "?");
            return 1;
        } finally {
            if (worker != null) {
                worker.close();
            }
            if (queue != null) {
                queue.close();
            }
            if (runtime != null) {
                runtime.close();
            }
        }
    }
}
