package io.github.paopaonb666.agentbase.core.collab;

import io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime;
import io.github.paopaonb666.agentbase.core.security.Identity;
import io.github.paopaonb666.agentbase.core.security.TenantContext;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/** 子 Agent 隔离执行器：独立工具白名单、超时、审计；父上下文不被污染。 */
public final class SubAgentRunner {

    public record Result(boolean ok, String output, String error, long durationMs) {}

    private final GovernanceRuntime governance;

    public SubAgentRunner() {
        this(GovernanceRuntime.current());
    }

    public SubAgentRunner(GovernanceRuntime governance) {
        this.governance = governance == null ? GovernanceRuntime.current() : governance;
    }

    public Result run(SubAgentSpec spec, String input, Function<String, String> executor) {
        long started = System.nanoTime();
        Identity identity = TenantContext.current();
        ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "subagent-" + spec.module());
            t.setDaemon(true);
            return t;
        });
        try {
            Future<String> future = pool.submit(() -> {
                SubAgentContext.setAllowedTools(spec.allowedTools());
                try {
                    return executor.apply(input);
                } finally {
                    SubAgentContext.clear();
                }
            });
            String output = future.get((long) (spec.timeoutSeconds() * 1000), TimeUnit.MILLISECONDS);
            long ms = (System.nanoTime() - started) / 1_000_000;
            audit(identity, spec, "ok", ms);
            return new Result(true, output, null, ms);
        } catch (TimeoutException e) {
            pool.shutdownNow();
            long ms = (System.nanoTime() - started) / 1_000_000;
            audit(identity, spec, "timeout", ms);
            return new Result(false, null, "sub-agent timeout after " + spec.timeoutSeconds() + "s", ms);
        } catch (ExecutionException e) {
            long ms = (System.nanoTime() - started) / 1_000_000;
            Throwable cause = e.getCause() == null ? e : e.getCause();
            audit(identity, spec, "error", ms);
            return new Result(false, null, cause.getMessage(), ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            long ms = (System.nanoTime() - started) / 1_000_000;
            audit(identity, spec, "interrupted", ms);
            return new Result(false, null, "interrupted", ms);
        } finally {
            pool.shutdownNow();
        }
    }

    private void audit(Identity identity, SubAgentSpec spec, String outcome, long ms) {
        try {
            governance.audit().record(identity.tenantId(), identity.userId(), "subagent.run",
                    "agent", spec.module(), "{\"outcome\":\"" + outcome
                            + "\",\"duration_ms\":" + ms + "}");
        } catch (Exception ignored) {
        }
    }
}
