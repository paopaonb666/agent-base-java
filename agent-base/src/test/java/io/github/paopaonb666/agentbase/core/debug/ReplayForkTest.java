package io.github.paopaonb666.agentbase.core.debug;

import io.github.paopaonb666.agentbase.core.audit.AuditService;
import io.github.paopaonb666.agentbase.core.audit.InMemoryAuditStore;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.run.MemoryRunStore;
import io.github.paopaonb666.agentbase.core.run.NewRunRequest;
import io.github.paopaonb666.agentbase.core.run.RunInput;
import io.github.paopaonb666.agentbase.core.run.RunKind;
import io.github.paopaonb666.agentbase.core.run.RunRecord;
import io.github.paopaonb666.agentbase.core.run.RunService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P1-7 真实回放 fork：recorded fork 生成可执行 run，审计链关联可验证。 */
class ReplayForkTest {

    @Test
    void recordedForkCreatesExecutableRunAndAuditLink() {
        MemoryRunStore store = new MemoryRunStore();
        Settings settings = Settings.load(Map.of("ENV", "development"), null);
        RunService runs = new RunService(store, settings);
        AuditService audit = new AuditService(new InMemoryAuditStore());
        RunRecord original = runs.createRun(
                new NewRunRequest("run_orig", "u1", "chat", "chat", "chat:t1",
                        RunKind.INVOKE, "chat", "main", null),
                new RunInput("run_orig", "原始问题", List.of(), null, false));
        assertEquals("queued", original.status().wire());

        ReplayService.DataSource data = new ReplayService.DataSource() {
            @Override public Object run(String runId) {
                return store.findRun(runId).orElse(null);
            }

            @Override public Object input(String runId) {
                return store.findRunInput(runId).orElse(null);
            }
        };
        ReplayService replay = new ReplayService(audit, data, runs);
        Map<String, Object> fork = replay.forkRecorded("default", "run_orig", "run_fork");

        assertEquals("queued", fork.get("status"));
        assertEquals("recorded-run-created", fork.get("side_effects"));
        RunRecord created = store.findRun("run_fork").orElseThrow();
        assertEquals("queued", created.status().wire());
        assertEquals("u1", created.userId());
        assertEquals("chat:fork-run_fork", created.threadId());
        assertEquals("run_orig", created.parentRunId());
        assertEquals("原始问题", store.findRunInput("run_fork").orElseThrow().message());

        // 新 run 可被 worker claim 执行。
        var claim = runs.claim("run_fork", "worker-1");
        assertNotNull(claim);
        assertEquals("running", claim.run().status().wire());

        assertTrue(audit.verify("default"), "审计哈希链必须完整");
        assertTrue(audit.listAll("default").stream()
                .anyMatch(e -> "replay.fork".equals(e.action())
                        && "run_fork".equals(e.resourceId())
                        && e.payloadJson().contains("run_orig")));
    }

    @Test
    void recordedForkWithoutRunServiceRemainsMetadataOnly() {
        AuditService audit = new AuditService(new InMemoryAuditStore());
        ReplayService replay = new ReplayService(audit);
        Map<String, Object> fork = replay.forkRecorded("default", "run-1", "run-2");
        assertEquals("recorded", fork.get("status"));
        assertEquals("replayed-from-record", fork.get("side_effects"));
        assertEquals("run-1", fork.get("forked_from"));
    }
}
