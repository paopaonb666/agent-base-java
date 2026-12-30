package io.github.paopaonb666.agentbase.core.run;

import dev.langchain4j.agent.tool.ToolSpecification;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.NodeContext;
import io.github.paopaonb666.agentbase.core.graph.RunConfig;
import io.github.paopaonb666.agentbase.core.tools.AgentTool;
import io.github.paopaonb666.agentbase.core.tools.ToolPool;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** W2 T15 工具栅栏：assertHeld 失败时不发出工具请求；DB 校验失败按丢失处理。 */
class LeaseGuardTest {

    private static AgentTool countingTool(AtomicInteger calls) {
        return new AgentTool() {
            @Override
            public String name() {
                return "echo";
            }

            @Override
            public String description() {
                return "test tool used to verify lease guard before external call";
            }

            @Override
            public ToolSpecification specification() {
                return ToolSpecification.builder().name(name()).description(description()).build();
            }

            @Override
            public String call(String argsJson, ToolContext ctx) {
                calls.incrementAndGet();
                return "ok";
            }
        };
    }

    private static NodeContext contextWithGuard(LeaseGuard guard) {
        return new NodeContext() {
            @Override
            public RunConfig config() {
                return RunConfig.of("chat:t1", "u1");
            }

            @Override
            public void emit(Object event) {
            }

            @Override
            public String callTool(String name, String argsJson) {
                return "";
            }

            @Override
            public ToolPool tools() {
                return null;
            }

            @Override
            public boolean cancelled() {
                return false;
            }

            @Override
            public LeaseGuard leaseGuard() {
                return guard;
            }
        };
    }

    @Test
    void toolPoolChecksGuardBeforeInvokingTool() {
        AtomicInteger calls = new AtomicInteger();
        ToolPool pool = ToolPool.build(List.of(countingTool(calls)), List.of(), 5.0, Map.of(), null);
        try {
            LeaseGuard guard = () -> {
                throw new RunLeaseLostException("run-1", "w", 1);
            };
            assertThrows(RunLeaseLostException.class, () -> pool.call("echo", "{}",
                    RunConfig.of("chat:t1", "u1"), contextWithGuard(guard)));
            assertEquals(0, calls.get(), "租约丢失不得真正调用工具");
        } finally {
            pool.close();
        }
    }

    @Test
    void dbLeaseGuardPassesForLiveLeaseAndFailsForStaleLease() {
        MemoryRunStore store = new MemoryRunStore();
        RunService service = new RunService(store, Settings.load(Map.of("ENV", "development"), null));
        RunRecord run = service.createRun(NewRunRequest.of("u1", "chat", "chat", "chat:t1"));
        RunClaim claim = service.claim(run.runId(), "worker-1");
        new DbLeaseGuard(store, claim.lease()).assertHeld();
        assertThrows(RunLeaseLostException.class,
                () -> new DbLeaseGuard(store, new RunLease(run.runId(), "other", 1, 1, null))
                        .assertHeld());
    }
}
