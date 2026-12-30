package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.config.Settings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W3 RunOutboxRelay：两阶段 pending→inflight→published、失败退避/dead、inflight 自愈。 */
class RunOutboxRelayTest {

    private MemoryRunStore store;
    private RunService service;

    @BeforeEach
    void setUp() {
        RunHealth.reset();
        store = new MemoryRunStore();
        service = new RunService(store, Settings.load(Map.of("ENV", "development"), null));
    }

    @AfterEach
    void tearDown() {
        RunHealth.reset();
    }

    private RunRecord create(String threadId) {
        return service.createRun(NewRunRequest.of("u1", "chat", "chat", threadId));
    }

    private static void ageOutbox(MemoryRunStore store, String eventId, Instant availableAt,
                                  Instant claimedAt) throws Exception {
        Field stateField = MemoryRunStore.class.getDeclaredField("state");
        stateField.setAccessible(true);
        Object state = stateField.get(store);
        Field outboxField = state.getClass().getDeclaredField("outbox");
        outboxField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, RunOutboxEvent> outbox = (Map<String, RunOutboxEvent>) outboxField.get(state);
        RunOutboxEvent e = outbox.get(eventId);
        outbox.put(eventId, new RunOutboxEvent(e.eventId(), e.eventType(), e.payloadJson(),
                e.status(), e.attempts(), e.createdAt(), availableAt, e.publishedAt(),
                e.claimedBy(), claimedAt));
    }

    @Test
    void relayPublishesPendingAndMarksPublished() {
        RunRecord run = create("chat:t1");
        String eventId = RunDispatch.eventId(run.runId(), 1);
        List<String> seen = new ArrayList<>();
        RunOutboxRelay relay = new RunOutboxRelay(store, e -> seen.add(e.eventId()), "relay-1", 10);
        assertEquals(1, relay.relayOnce());
        assertEquals(List.of(eventId), seen);
        RunOutboxEvent event = store.listOutboxEvents().get(0);
        assertEquals("published", event.status());
        assertNotNull(event.publishedAt());
        assertEquals(1, relay.publishedTotal());
        assertEquals(0, relay.relayOnce(), "已发布不重复投递");
        RunStore.OutboxStats stats = store.outboxStats();
        assertEquals(0, stats.pending());
        assertEquals(0, stats.dead());
    }

    @Test
    void publishFailureBacksOffAndBecomesDeadAfterTwentyAttempts() throws Exception {
        RunRecord run = create("chat:t1");
        String eventId = RunDispatch.eventId(run.runId(), 1);
        AtomicInteger calls = new AtomicInteger();
        RunOutboxRelay relay = new RunOutboxRelay(store, e -> {
            calls.incrementAndGet();
            throw new IllegalStateException("broker down");
        }, "relay-1", 10);
        assertEquals(0, relay.relayOnce());
        RunOutboxEvent afterFail = store.listOutboxEvents().get(0);
        assertEquals("pending", afterFail.status());
        assertEquals(1, afterFail.attempts());
        assertTrue(afterFail.availableAt().isAfter(Instant.now()), "失败按 available_at 退避");
        assertEquals(0, relay.relayOnce(), "退避期内不重试");
        assertEquals(1, calls.get());
        assertEquals(1, relay.publishFailures());

        for (int i = 2; i <= 20; i++) {
            RunOutboxEvent current = store.listOutboxEvents().get(0);
            ageOutbox(store, eventId, Instant.now().minusSeconds(1), null);
            assertEquals(0, relay.relayOnce());
            RunOutboxEvent next = store.listOutboxEvents().get(0);
            assertEquals(i, next.attempts());
            if (i == 20) {
                assertEquals("dead", next.status());
                assertNull(next.claimedBy());
            } else {
                assertEquals("pending", next.status());
                assertTrue(next.availableAt().isAfter(Instant.now()));
            }
        }
        assertEquals(20, relay.publishFailures());
        assertEquals(1, store.outboxStats().dead());
        assertEquals("dead", store.listOutboxEvents().get(0).status());
        assertEquals(0, relay.relayOnce(), "dead 不再领取");
    }

    @Test
    void staleInflightIsResetToPendingAndReclaimed() throws Exception {
        RunRecord run = create("chat:t1");
        String eventId = RunDispatch.eventId(run.runId(), 1);
        List<RunOutboxEvent> claimed = store.claimOutboxBatch("dead-relay", 10);
        assertEquals(1, claimed.size());
        assertEquals("inflight", claimed.get(0).status());
        assertEquals("dead-relay", claimed.get(0).claimedBy());
        ageOutbox(store, eventId, Instant.now(), Instant.now().minusSeconds(130));
        assertEquals(1, store.resetStaleOutboxInflight(120));
        RunOutboxEvent reset = store.listOutboxEvents().get(0);
        assertEquals("pending", reset.status());
        assertNull(reset.claimedBy());
        assertNull(reset.claimedAt());

        List<String> published = new ArrayList<>();
        RunOutboxRelay relay = new RunOutboxRelay(store, e -> published.add(e.eventId()),
                "relay-2", 10);
        assertEquals(1, relay.relayOnce());
        assertEquals(List.of(eventId), published);
        assertEquals("published", store.listOutboxEvents().get(0).status());
    }
}
