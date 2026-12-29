package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.llm.CircuitBreakedModelRuntime;
import io.github.paopaonb666.agentbase.core.llm.LangChain4jRuntime;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Run 领域工具：UUIDv7、错误码分类、截断、记录校验、RunDispatch 键。 */
class RunDomainTest {

    @Test
    void uuidV7HasVersion7AndVariantBitsAndIsLowercase() {
        String id = RunIds.newRunId();
        assertTrue(id.matches("[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"), id);
        assertEquals(36, id.length());
        assertFalse(id.equals(RunIds.newRunId()));
    }

    @Test
    void errorClassifierMapsLlmCausesAndTreatsOthersAsInternal() {
        assertEquals(RunErrorCode.LLM_UNAVAILABLE, RunErrorClassifier.classify(
                new CircuitBreakedModelRuntime.CircuitOpenException("open", 1)));
        assertEquals(RunErrorCode.LLM_UNAVAILABLE, RunErrorClassifier.classify(
                new RuntimeException(new LangChain4jRuntime.StreamStalledException("stalled"))));
        assertEquals(RunErrorCode.INTERNAL_ERROR, RunErrorClassifier.classify(
                new SQLException("write failed")));
        assertEquals(RunErrorCode.INTERNAL_ERROR, RunErrorClassifier.classify(
                new IllegalStateException("boom")));
        assertEquals(RunErrorCode.INTERNAL_ERROR, RunErrorClassifier.classify(null));
        assertTrue(RunErrorClassifier.retryable(RunErrorCode.LLM_UNAVAILABLE));
        assertFalse(RunErrorClassifier.retryable(RunErrorCode.INTERNAL_ERROR));
    }

    @Test
    void truncationCountsUnicodeCodePoints() {
        assertEquals("abc", RunTexts.truncate("abc", 5));
        assertEquals("ab", RunTexts.truncate("abcdef", 2));
        assertEquals(null, RunTexts.truncate(null, 2));
        String emoji = "😀".repeat(5);
        assertEquals("😀😀", RunTexts.truncate(emoji, 2));
        assertEquals(2, RunTexts.truncate(emoji, 2).codePointCount(0, 4));
        assertThrows(IllegalArgumentException.class, () -> RunTexts.truncate("x", -1));
        assertEquals(512, RunTexts.truncateErrorMessage("a".repeat(600)).length());
        assertEquals("x", RunTexts.truncateErrorMessage("x"));
    }

    @Test
    void dispatchEventIdIsMd5OfRunExecuteRunIdSeq() {
        String runId = "018f0000-0000-7000-8000-000000000001";
        String expected = RunDispatch.md5Hex("run.execute:" + runId + ":1");
        assertEquals(expected, RunDispatch.eventId(runId, 1));
        assertEquals(32, expected.length());
        assertTrue(expected.matches("[0-9a-f]{32}"));
        assertEquals("{\"run_id\":\"" + runId + "\"}", RunDispatch.payload(runId));
        assertEquals(RunDispatch.eventId(runId, 1), RunDispatch.eventId(runId, 1));
        assertFalse(RunDispatch.eventId(runId, 1).equals(RunDispatch.eventId(runId, 2)));
    }

    @Test
    void recordsValidateRequiredFieldsAndDefaults() {
        NewRunRequest request = NewRunRequest.of("u1", "chat", "chat", "chat:t1");
        assertEquals(36, request.runId().length());
        assertEquals(RunKind.INVOKE, request.kind());
        assertEquals("chat", request.mode());
        assertEquals("main", request.profile());
        assertThrows(IllegalArgumentException.class, () -> NewRunRequest.of("", "chat", "chat", "t"));
        assertThrows(IllegalArgumentException.class, () -> NewRunRequest.of("u", "", "chat", "t"));
        assertThrows(IllegalArgumentException.class, () -> NewRunRequest.of("u", "chat", "", "t"));
        assertThrows(IllegalArgumentException.class, () -> NewRunRequest.of("u", "chat", "chat", ""));
        assertThrows(IllegalArgumentException.class, () -> new NewRunRequest("x".repeat(37),
                "u", "chat", "chat", "t", null, null, null, null));
        RunInsert insert = new RunInsert("r1", "u", "chat", "chat", "t", null, null, null, null, null);
        assertEquals(RunKind.INVOKE, insert.kind());
        assertEquals("chat", insert.mode());
        assertEquals("main", insert.profile());
        assertThrows(IllegalArgumentException.class,
                () -> new RunInsert("", "u", "m", "g", "t", null, null, null, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> new RunInsert("r", "", "m", "g", "t", null, null, null, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> new RunInsert("r", "u", "", "g", "t", null, null, null, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> new RunInsert("r", "u", "m", "", "t", null, null, null, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> new RunInsert("r", "u", "m", "g", "", null, null, null, null, null));
        assertThrows(IllegalArgumentException.class, () -> new RunEventDraft("", "{}"));
        assertThrows(IllegalArgumentException.class, () -> new RunEventDraft("x".repeat(17), "{}"));
        assertThrows(IllegalArgumentException.class, () -> new RunEventDraft("step", null));
        RunEventDraft draft = new RunEventDraft("step", "{}");
        assertEquals("step", draft.eventType());
        assertThrows(IllegalArgumentException.class, () -> new RunLease("", "o", 1, 1, null));
        assertThrows(IllegalArgumentException.class, () -> new RunLease("r", "", 1, 1, null));
        assertThrows(IllegalArgumentException.class, () -> new RunLease("r", "o", 0, 1, null));
        assertThrows(IllegalArgumentException.class, () -> new RunLease("r", "o", 1, 0, null));
        assertThrows(IllegalArgumentException.class, () -> RunRecord.builder().status(null).build());
        RunRecord record = RunRecord.builder().runId("r").status(RunStatus.QUEUED).build();
        assertEquals(RunKind.INVOKE, record.kind());
        assertEquals("chat", record.mode());
        assertEquals("main", record.profile());
        RunRecord copy = RunRecord.builder(record).attempt(2).build();
        assertEquals(2, copy.attempt());
        assertEquals("r", copy.runId());
        assertEquals(RunErrorCode.THREAD_BUSY.wire(), "thread_busy");
        assertTrue(new RunSteer(1, "r", "u", "user", "hi", null, Instant.now()).consumed() == false);
        assertTrue(new RunSteer(1, "r", "u", "user", "hi", Instant.now(), Instant.now()).consumed());
        assertEquals(List.of(), new ThreadDeletionResult("t", null).cancelledRunIds());
        assertEquals("r", new RunNotFoundException("r").runId());
        RunConflictException conflict = new RunConflictException("thread_busy", "m", "r", RunStatus.PAUSED);
        assertEquals("r", conflict.blockingRunId());
        assertEquals(RunStatus.PAUSED, conflict.blockingStatus());
        assertEquals("thread_busy", conflict.reason());
        RunQuotaExceededException quota = new RunQuotaExceededException("rate_limited", "m", 3, 3);
        assertEquals(3, quota.current());
        assertEquals(3, quota.limit());
        assertEquals("rate_limited", quota.reason());
        assertEquals("r", new RunLeaseLostException("r", "o", 2).runId());
        assertEquals("o", new RunLeaseLostException("r", "o", 2).owner());
        assertEquals(2, new RunLeaseLostException("r", "o", 2).epoch());
        assertEquals("run_conflict", new RunConflictException("run_conflict", "m").reason());
        assertNotNull(new RunLease("r", "o", 1, 1, null));
        assertEquals(RunErrorCode.CURSOR_NODE_REMOVED.wire(), "cursor_node_removed");
        assertEquals(Events.RunTermination.PAUSED, Events.RunTermination.valueOf("PAUSED"));
    }
}
