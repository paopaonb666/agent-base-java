package io.github.paopaonb666.agentbase.entrypoints.worker;

import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.run.RunClaim;
import io.github.paopaonb666.agentbase.core.run.RunExecutor;
import io.github.paopaonb666.agentbase.core.run.RunHealth;
import io.github.paopaonb666.agentbase.core.run.RunLeaseLostException;
import io.github.paopaonb666.agentbase.entrypoints.server.RunLiveBridge;
import io.github.paopaonb666.agentbase.core.run.RunRecord;
import io.github.paopaonb666.agentbase.core.run.RunService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Run worker 执行体（W3）：收到投递 → claim（0 行直接返回，消息只是唤醒
 * 提示）→ 取图/输入 → RunExecutor 执行；SIGTERM drain 时先等在途完成，
 * 超时则逐条优雅让出（attempt-1 + 新 dispatch_seq 入队，lease_epoch 不回退）
 * 并协作中断本地线程；旧线程后续写入被租约 fencing 拒绝。
 */
public final class RunWorker implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(RunWorker.class);

    @FunctionalInterface
    public interface InputSource {
        GraphState inputFor(RunRecord run);
    }

    private static final class ActiveRun {
        final RunClaim claim;
        final Thread thread;

        ActiveRun(RunClaim claim, Thread thread) {
            this.claim = claim;
            this.thread = thread;
        }
    }

    private final Settings settings;
    private final AgentRuntime runtime;
    private final RunService service;
    private final RunExecutor executor;
    private final InputSource inputSource;
    private final String ownerId;
    private final ConcurrentHashMap<String, ActiveRun> active = new ConcurrentHashMap<>();
    private final AtomicBoolean draining = new AtomicBoolean(false);

    public RunWorker(Settings settings, AgentRuntime runtime, RunService service,
                     RunExecutor executor, InputSource inputSource, String ownerId) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.service = Objects.requireNonNull(service, "service");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.inputSource = inputSource == null ? run -> new GraphState() : inputSource;
        this.ownerId = ownerId == null || ownerId.isEmpty()
                ? "run-worker-" + UUID.randomUUID() : ownerId;
    }

    public String ownerId() {
        return ownerId;
    }

    public boolean draining() {
        return draining.get();
    }

    public int activeCount() {
        return active.size();
    }

    /** 同步处理一次投递；返回 true 表示本 worker 成功 claim 并执行（无论终态）。 */
    public boolean handleRun(String runId) {
        if (runId == null || runId.isEmpty() || draining.get()) {
            return false;
        }
        RunClaim claim = service.claim(runId, ownerId);
        if (claim == null) {
            return false;
        }
        ActiveRun current = new ActiveRun(claim, Thread.currentThread());
        active.put(runId, current);
        try {
            CompiledGraph graph = runtime.graph(claim.run().graphModule());
            if (graph == null) {
                throw new IllegalStateException("graph not found: " + claim.run().graphModule());
            }
            GraphState input = inputSource.inputFor(claim.run());
            RunLiveBridge bridge = new RunLiveBridge(runtime.settings().run, runtime.redis(),
                    runtime.runStore(), null);
            io.github.paopaonb666.agentbase.core.graph.EventSink liveTap = bridge.liveTap(runId);
            executor.execute(claim, graph, input, runtime.settings().agentRecursionLimit, liveTap);
            tapTerminal(runId, liveTap);
            return true;
        } catch (RunLeaseLostException e) {
            LOG.warn("run-worker: 租约丢失（旧进程/被接管），停止写入 run={}：{}",
                    runId, e.getMessage());
            return false;
        } catch (Throwable e) {
            LOG.warn("run-worker: 执行异常 run={}：{}", runId, e.toString());
            return false;
        } finally {
            active.remove(runId, current);
        }
    }

    private void tapTerminal(String runId, io.github.paopaonb666.agentbase.core.graph.EventSink liveTap) {
        io.github.paopaonb666.agentbase.core.run.RunStore store = runtime.runStore();
        if (store == null) {
            return;
        }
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

    /**
     * SIGTERM drain：停止接新 → 等待在途至多 timeoutSeconds → 仍存活的
     * 先优雅让出（清租约 + attempt-1 + 新 dispatch_seq）再中断线程。
     * 返回优雅让出条数。
     */
    public int drainAndStop(int timeoutSeconds) {
        draining.set(true);
        LOG.info("run-worker: drain 开始 active={} timeout={}s", active.size(), timeoutSeconds);
        long deadline = System.nanoTime() + Math.max(1, timeoutSeconds) * 1_000_000_000L;
        while (!active.isEmpty() && System.nanoTime() < deadline) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        List<ActiveRun> remaining = new ArrayList<>(active.values());
        int yielded = 0;
        for (ActiveRun run : remaining) {
            try {
                service.yieldRun(run.claim.lease());
                yielded++;
                RunHealth.recordDrainYield();
                LOG.info("run-worker: drain 优雅让出 run={} attempt={}",
                        run.claim.run().runId(), run.claim.run().attempt());
            } catch (RuntimeException e) {
                LOG.warn("run-worker: drain 让出跳过（run 已终态或租约已变化）run={}：{}",
                        run.claim.run().runId(), e.toString());
            }
            if (run.thread != null) {
                run.thread.interrupt();
            }
        }
        long unwindDeadline = System.nanoTime() + 2_000_000_000L;
        while (!active.isEmpty() && System.nanoTime() < unwindDeadline) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        LOG.info("run-worker: drain 结束 yielded={} remaining={}", yielded, active.size());
        return yielded;
    }

    @Override
    public void close() {
        draining.set(true);
    }
}
