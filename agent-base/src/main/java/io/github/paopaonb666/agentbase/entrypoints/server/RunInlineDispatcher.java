package io.github.paopaonb666.agentbase.entrypoints.server;

import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.run.RunClaim;
import io.github.paopaonb666.agentbase.core.run.RunExecutor;
import io.github.paopaonb666.agentbase.core.run.RunFinalizer;
import io.github.paopaonb666.agentbase.core.run.RunInput;
import io.github.paopaonb666.agentbase.core.run.RunRecord;
import io.github.paopaonb666.agentbase.core.run.RunService;
import io.github.paopaonb666.agentbase.core.run.RunStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * inline 模式执行器（W4）：{@code POST /v1/runs} 创建 queued run 后在 app
 * 进程内异步 claim 并执行（{@link RunExecutor}）；queue 模式不提交（由独立
 * worker 消费 outbox 投递）。输入快照来自 {@code run_inputs}（W4）。
 */
public final class RunInlineDispatcher implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(RunInlineDispatcher.class);

    private final Settings settings;
    private final AgentRuntime runtime;
    private final RunStore store;
    private final RunService service;
    private final RunExecutor executor;
    private final ExecutorService pool;
    private final String ownerId;

    public RunInlineDispatcher(Settings settings, AgentRuntime runtime, RunStore store) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.store = Objects.requireNonNull(store, "store");
        this.service = new RunService(store, settings);
        this.executor = new RunExecutor(store, service, settings, new RunFinalizer(store,
                io.github.paopaonb666.agentbase.core.run.RunTreeTails.writer(runtime, settings),
                run -> io.github.paopaonb666.agentbase.extensions.taskqueue.TaskHandlers
                        .dispatchCapture(runtime, run),
                null));
        int threads = Math.max(1, settings.run.workerConcurrency);
        AtomicInteger seq = new AtomicInteger();
        this.pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "run-inline-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        this.ownerId = "run-inline-" + UUID.randomUUID();
    }

    public boolean enabled() {
        return "inline".equals(settings.run.executionMode);
    }

    /** 异步提交一次执行（queue 模式或空 runId 直接忽略）。 */
    public void submit(String runId) {
        if (!enabled() || runId == null || runId.isEmpty()) {
            return;
        }
        pool.submit(() -> execute(runId));
    }

    /** 同步执行（测试可直接调用）。 */
    public void execute(String runId) {
        if (!enabled() || runId == null || runId.isEmpty()) {
            return;
        }
        RunClaim claim = service.claim(runId, ownerId);
        if (claim == null) {
            return;
        }
        RunRecord run = claim.run();
        CompiledGraph graph = runtime.graph(run.graphModule());
        if (graph == null) {
            LOG.warn("run-inline: graph 不存在 run={} graph_module={}", runId, run.graphModule());
            service.fail(claim.lease(), io.github.paopaonb666.agentbase.core.run.RunErrorCode.INTERNAL_ERROR,
                    "graph not found: " + run.graphModule());
            return;
        }
        GraphState input = inputFor(run);
        RunLiveBridge bridge = new RunLiveBridge(settings.run, runtime.redis(), store, null);
        io.github.paopaonb666.agentbase.core.graph.EventSink liveTap = bridge.liveTap(runId);
        try {
            executor.execute(claim, graph, input, settings.agentRecursionLimit, liveTap);
            tapTerminal(runId, liveTap);
        } catch (RuntimeException e) {
            LOG.warn("run-inline: 执行异常 run={}：{}", runId, e.toString());
        }
    }

    private void tapTerminal(String runId, io.github.paopaonb666.agentbase.core.graph.EventSink liveTap) {
        RunRecord done = store.findRun(runId).orElse(null);
        if (done == null || !done.status().isTerminal()) {
            return;
        }
        if (done.status() == io.github.paopaonb666.agentbase.core.run.RunStatus.FAILED) {
            liveTap.accept(new io.github.paopaonb666.agentbase.extensions.events.Events.ErrorEvent(
                    done.errorMessage() == null ? "run failed" : done.errorMessage(),
                    done.errorCode(), runId));
        }
        io.github.paopaonb666.agentbase.extensions.events.Events.RunTermination termination =
                switch (done.status()) {
                    case FAILED -> io.github.paopaonb666.agentbase.extensions.events.Events.RunTermination.FAILED;
                    case CANCELLED -> io.github.paopaonb666.agentbase.extensions.events.Events.RunTermination.CANCELLED;
                    default -> "partial".equals(done.outcome())
                            ? io.github.paopaonb666.agentbase.extensions.events.Events.RunTermination.PARTIAL
                            : io.github.paopaonb666.agentbase.extensions.events.Events.RunTermination.DONE;
                };
        liveTap.accept(new io.github.paopaonb666.agentbase.extensions.events.Events.DoneEvent(
                done.threadId(), termination, runId));
    }

    private GraphState inputFor(RunRecord run) {
        RunInput input = store.findRunInput(run.runId()).orElse(null);
        return input == null ? new GraphState()
                : io.github.paopaonb666.agentbase.entrypoints.server.routes.RunInputs
                        .build(runtime, run, input);
    }

    @Override
    public void close() {
        pool.shutdownNow();
        try {
            pool.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
