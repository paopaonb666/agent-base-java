package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.llm.UsageContext;
import io.github.paopaonb666.agentbase.core.security.Identity;
import io.github.paopaonb666.agentbase.core.security.TenantContext;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LegacyRunRecorderTest {

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    private static Settings settings() {
        return Settings.load(Map.of("ENV", "development", "LLM_API_KEY", "test"), null);
    }

    private static LegacyRunRecorder start(MemoryRunStore store, String resumeOf, RunKind kind,
                                           List<String> attachments, boolean regenerate) {
        return LegacyRunRecorder.start(store, settings(), "user-1", "chat", "chat",
                "thread-" + System.nanoTime(), "auto", "default", kind, resumeOf,
                "hello", attachments, "parent-1", regenerate);
    }

    @Test
    void startReturnsNullWhenStoreMissing() {
        assertNull(LegacyRunRecorder.start(null, settings(), "u", "m", "g", "t", "auto",
                "default", RunKind.INVOKE, null, "hi", null, null, false));
    }

    @Test
    void startPersistsRunAndInputWithoutOutbox() {
        TenantContext.set(Identity.of("tenant-x", "user-1", Set.of()));
        MemoryRunStore store = new MemoryRunStore();
        LegacyRunRecorder rec = start(store, null, null, null, false);
        assertNotNull(rec);
        assertNotNull(rec.lease());
        assertEquals(rec.runId(), rec.lease().runId());

        RunRecord run = store.findRun(rec.runId()).orElseThrow();
        assertEquals("user-1", run.userId());
        assertEquals("chat", run.module());
        assertEquals("chat", run.graphModule());
        assertEquals("auto", run.mode());
        assertEquals("default", run.profile());
        assertEquals(RunKind.INVOKE, run.kind());
        assertEquals(RunStatus.RUNNING, run.status());
        assertEquals(1, run.attempt());
        assertEquals("tenant-x", run.tenantId());
        assertEquals("legacy-", run.leaseOwner().substring(0, "legacy-".length()));
        assertNotNull(run.leaseExpiresAt());
        assertNotNull(run.startedAt());
        assertNotNull(run.heartbeatAt());
        assertNull(run.queuedAt());

        RunInput input = store.findRunInput(rec.runId()).orElseThrow();
        assertEquals("hello", input.message());
        assertTrue(input.attachments().isEmpty());
        assertEquals("parent-1", input.parentNodeId());
        assertFalse(input.regenerate());
        assertTrue(store.listOutboxEvents().isEmpty());
    }

    @Test
    void startHonorsExplicitKindAttachmentsAndRegenerate() {
        MemoryRunStore store = new MemoryRunStore();
        LegacyRunRecorder rec = LegacyRunRecorder.start(store, settings(), "user-1", "chat", "chat",
                "thread-explicit", "queue", "profile-x", RunKind.CONTINUE, null,
                "hi", List.of("f1", "f2"), "parent-x", true);
        RunRecord run = store.findRun(rec.runId()).orElseThrow();
        assertEquals(RunKind.CONTINUE, run.kind());
        assertEquals("queue", run.mode());
        assertEquals("profile-x", run.profile());
        RunInput input = store.findRunInput(rec.runId()).orElseThrow();
        assertEquals(List.of("f1", "f2"), input.attachments());
        assertEquals("parent-x", input.parentNodeId());
        assertTrue(input.regenerate());
    }

    @Test
    void startResumesPausedPreviousRun() {
        MemoryRunStore store = new MemoryRunStore();
        LegacyRunRecorder previous = start(store, null, RunKind.INVOKE, null, false);
        assertTrue(previous.complete(Events.RunTermination.PAUSED, null, List.of()));
        RunRecord paused = store.findRun(previous.runId()).orElseThrow();
        assertEquals(RunStatus.PAUSED, paused.status());

        LegacyRunRecorder next = start(store, previous.runId(), RunKind.RESUME, null, false);
        RunRecord old = store.findRun(previous.runId()).orElseThrow();
        assertEquals(RunStatus.RESUMED, old.status());
        assertEquals("resumed", old.outcome());
        assertEquals(next.runId(), old.consumedByRunId());
        assertNotNull(old.endedAt());
        assertNull(old.leaseOwner());
        assertNull(old.leaseExpiresAt());
        RunRecord fresh = store.findRun(next.runId()).orElseThrow();
        assertEquals(previous.runId(), fresh.resumeOf());
        assertEquals(RunStatus.RUNNING, fresh.status());
    }

    @Test
    void startIgnoresMissingOrNonPausedResumeOf() {
        MemoryRunStore store = new MemoryRunStore();
        LegacyRunRecorder running = start(store, null, RunKind.INVOKE, null, false);
        LegacyRunRecorder fromRunning = start(store, running.runId(), RunKind.RESUME, null, false);
        assertEquals(RunStatus.RUNNING, store.findRun(running.runId()).orElseThrow().status());
        assertEquals(running.runId(), store.findRun(fromRunning.runId()).orElseThrow().resumeOf());

        LegacyRunRecorder fromMissing = start(store, "missing-run", RunKind.RESUME, null, false);
        assertEquals("missing-run", store.findRun(fromMissing.runId()).orElseThrow().resumeOf());

        LegacyRunRecorder fromBlank = start(store, "   ", RunKind.RESUME, null, false);
        assertEquals("   ", store.findRun(fromBlank.runId()).orElseThrow().resumeOf());
    }

    @Test
    void attributionCarriesRunFieldsAndRecordsUsage() {
        MemoryRunStore store = new MemoryRunStore();
        LegacyRunRecorder rec = start(store, null, RunKind.INVOKE, null, false);
        UsageContext.Attribution attr = rec.attribution();
        assertEquals(rec.runId(), attr.runId());
        assertEquals("user-1", attr.userId());
        assertEquals("chat", attr.module());
        assertEquals(store.findRun(rec.runId()).orElseThrow().threadId(), attr.threadId());
        assertEquals("run", attr.source());
        assertEquals(1, attr.attempt());

        attr.runSink().accept(new UsageRecordDraft(null, null, null, null, "run", "main",
                "m1", 10, 5, 15, 20, true, 0, null, 0));
        attr.runSink().accept(new UsageRecordDraft("other-run", "other-user", "other-module",
                "other-thread", "run", "fast", "m2", 3, 2, 5, 7, false, 1, "timeout", 2));
        assertTrue(rec.complete(Events.RunTermination.DONE, null, List.of()));

        List<UsageRecord> usage = store.listUsageByRun(rec.runId());
        assertEquals(1, usage.size());
        assertEquals(rec.runId(), usage.get(0).runId());
        assertEquals("user-1", usage.get(0).userId());
        assertEquals("chat", usage.get(0).module());
        assertEquals(store.findRun(rec.runId()).orElseThrow().threadId(), usage.get(0).threadId());
        assertEquals(1, usage.get(0).attempt());
        List<UsageRecord> other = store.listUsageByUser("other-user", 10);
        assertEquals(1, other.size());
        assertEquals("other-run", other.get(0).runId());
        assertEquals(2, other.get(0).attempt());
        assertEquals(13, store.findRun(rec.runId()).orElseThrow().promptTokens());
        assertEquals(7, store.findRun(rec.runId()).orElseThrow().completionTokens());
        assertEquals(2, store.findRun(rec.runId()).orElseThrow().llmCalls());
    }

    @Test
    void completeAppendsHeaderAndEventsAndIsIdempotent() {
        MemoryRunStore store = new MemoryRunStore();
        LegacyRunRecorder rec = start(store, null, RunKind.INVOKE, null, false);
        List<RunEventDraft> events = List.of(new RunEventDraft("delta", "{\"text\":\"hi\"}"));
        assertTrue(rec.complete(Events.RunTermination.DONE, null, events));
        assertFalse(rec.complete(Events.RunTermination.DONE, null, events));

        List<RunEventRecord> stored = store.listEvents(rec.runId(), 0, 100);
        assertEquals(2, stored.size());
        assertEquals("run", stored.get(0).eventType());
        assertTrue(stored.get(0).eventJson().contains(rec.runId()));
        assertTrue(stored.get(0).eventJson().contains("\"attempt\":1"));
        assertEquals("delta", stored.get(1).eventType());
        assertEquals("{\"text\":\"hi\"}", stored.get(1).eventJson());

        RunRecord run = store.findRun(rec.runId()).orElseThrow();
        assertEquals(RunStatus.SUCCEEDED, run.status());
        assertEquals("done", run.outcome());
        assertNull(run.errorCode());
        assertNull(run.errorMessage());
        assertNotNull(run.endedAt());
        assertNotNull(run.finalizedAt());
        assertNull(run.leaseOwner());
        assertNull(run.leaseExpiresAt());
    }

    @Test
    void completeSkipsHeaderWhenEventsExistAndHandlesNullEventsAndMissingStartedAt() {
        MemoryRunStore store = new MemoryRunStore();
        LegacyRunRecorder rec = start(store, null, RunKind.INVOKE, null, false);
        store.inTransaction(tx -> {
            RunRecord current = tx.lockRun(rec.runId());
            tx.updateRun(RunRecord.builder(current).startedAt(null).build());
            tx.appendEvents(rec.runId(), rec.lease().owner(), rec.lease().epoch(), 1,
                    List.of(new RunEventDraft("step", "{}")));
            return null;
        });
        assertTrue(rec.complete(Events.RunTermination.DONE, null, null));
        List<RunEventRecord> stored = store.listEvents(rec.runId(), 0, 100);
        assertEquals(1, stored.size());
        assertEquals("step", stored.get(0).eventType());
    }

    @Test
    void completeSkipsHeaderWhenOnlyEmptyEventsList() {
        MemoryRunStore store = new MemoryRunStore();
        LegacyRunRecorder rec = start(store, null, RunKind.INVOKE, null, false);
        assertTrue(rec.complete(Events.RunTermination.DONE, null, new ArrayList<>()));
        List<RunEventRecord> stored = store.listEvents(rec.runId(), 0, 100);
        assertEquals(1, stored.size());
        assertEquals("run", stored.get(0).eventType());
        assertNotNull(stored.get(0).eventJson());
        assertEquals(1, stored.get(0).attempt());
    }

    @Test
    void completeMapsAllTerminationsAndErrorMessages() {
        record Case(Events.RunTermination term, Throwable error, RunStatus status, String outcome,
                    String errorCode, String errorMessage, boolean ended, boolean finalized) {}
        List<Case> cases = List.of(
                new Case(Events.RunTermination.DONE, null, RunStatus.SUCCEEDED, "done", null, null, true, true),
                new Case(Events.RunTermination.PARTIAL, null, RunStatus.SUCCEEDED, "partial", null, null, true, true),
                new Case(Events.RunTermination.PAUSED, null, RunStatus.PAUSED, "paused", null, null, false, false),
                new Case(Events.RunTermination.CANCELLED, new IllegalStateException("boom"), RunStatus.CANCELLED,
                        "cancelled", null, "boom", true, true),
                new Case(Events.RunTermination.RECURSION_LIMIT, new IllegalStateException("boom"),
                        RunStatus.FAILED, "recursion_limit", "recursion_limit", "boom", true, true),
                new Case(Events.RunTermination.THREAD_BUSY, new IllegalStateException("boom"),
                        RunStatus.FAILED, "thread_busy", "thread_busy", "boom", true, true),
                new Case(Events.RunTermination.FAILED, new IllegalStateException("boom"),
                        RunStatus.FAILED, "failed", "run_failed", "boom", true, true),
                new Case(Events.RunTermination.INTERNAL_ERROR, new IllegalStateException("boom"),
                        RunStatus.FAILED, "internal_error", "internal_error", "boom", true, true),
                new Case(null, null, RunStatus.FAILED, "internal_error", "internal_error", null, true, true),
                new Case(Events.RunTermination.FAILED, new RuntimeException(),
                        RunStatus.FAILED, "failed", "run_failed", "java.lang.RuntimeException", true, true));
        for (Case c : cases) {
            MemoryRunStore store = new MemoryRunStore();
            LegacyRunRecorder rec = start(store, null, RunKind.INVOKE, null, false);
            assertTrue(rec.complete(c.term(), c.error(), List.of()));
            RunRecord run = store.findRun(rec.runId()).orElseThrow();
            assertEquals(c.status(), run.status(), String.valueOf(c.term()));
            assertEquals(c.outcome(), run.outcome(), String.valueOf(c.term()));
            assertEquals(c.errorCode(), run.errorCode(), String.valueOf(c.term()));
            assertEquals(c.errorMessage(), run.errorMessage(), String.valueOf(c.term()));
            assertEquals(c.ended(), run.endedAt() != null, String.valueOf(c.term()));
            assertEquals(c.finalized(), run.finalizedAt() != null, String.valueOf(c.term()));
        }
    }

    @Test
    void completeDoesNothingWhenRunIsNotRunning() {
        MemoryRunStore store = new MemoryRunStore();
        LegacyRunRecorder rec = start(store, null, RunKind.INVOKE, null, false);
        store.inTransaction(tx -> {
            RunRecord current = tx.lockRun(rec.runId());
            tx.updateRun(RunRecord.builder(current).status(RunStatus.FAILED)
                    .outcome("external").endedAt(tx.now()).build());
            return null;
        });
        assertTrue(rec.complete(Events.RunTermination.DONE, null,
                List.of(new RunEventDraft("delta", "{}"))));
        RunRecord run = store.findRun(rec.runId()).orElseThrow();
        assertEquals(RunStatus.FAILED, run.status());
        assertEquals("external", run.outcome());
        assertTrue(store.listEvents(rec.runId(), 0, 100).isEmpty());
        assertTrue(store.listUsageByRun(rec.runId()).isEmpty());
    }
}
