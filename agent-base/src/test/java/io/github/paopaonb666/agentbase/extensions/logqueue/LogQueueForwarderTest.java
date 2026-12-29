package io.github.paopaonb666.agentbase.extensions.logqueue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.paopaonb666.agentbase.core.config.Settings;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 日志外送转发器（ADR-015）：序列化、有界队列、凑批、重试、退避、排空与指标。 */
class LogQueueForwarderTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    static final class FakePublisher implements LogQueuePublisher {
        int connectFailures;
        int publishFailures;
        Exception keepaliveError;
        Integer depth;
        int connectCalls;
        int publishCalls;
        int keepaliveCalls;
        boolean closed;
        final List<List<String>> batches = new ArrayList<>();
        final List<String> shipped = new ArrayList<>();

        @Override
        public void connect() throws Exception {
            connectCalls++;
            if (connectFailures > 0) {
                connectFailures--;
                throw new RuntimeException("connect_error");
            }
        }

        @Override
        public void publish(List<String> messages) throws Exception {
            publishCalls++;
            if (publishFailures > 0) {
                publishFailures--;
                throw new RuntimeException("publish_error");
            }
            batches.add(List.copyOf(messages));
            shipped.addAll(messages);
        }

        @Override
        public void keepalive() throws Exception {
            keepaliveCalls++;
            if (keepaliveError != null) {
                throw keepaliveError;
            }
        }

        @Override
        public Integer queueDepth() throws Exception {
            return depth;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    static final class FakeClock implements LongSupplier {
        long now = 100_000_000_000L;

        @Override
        public long getAsLong() {
            return now;
        }
    }

    static final class FakeSleeper implements LogQueueForwarder.Sleeper {
        final FakeClock clock;
        final List<Double> delays = new ArrayList<>();
        boolean advance = true;

        FakeSleeper(FakeClock clock) {
            this.clock = clock;
        }

        @Override
        public void sleep(double seconds) {
            delays.add(seconds);
            if (advance) {
                clock.now += (long) (seconds * 1_000_000_000L);
            }
        }
    }

    private static Settings.LogQueueSettings settings() {
        return new Settings().logQueue;
    }

    private static LogQueueForwarder make(FakePublisher publisher, FakeSleeper sleeper,
                                          java.util.function.Consumer<Settings.LogQueueSettings> tune) {
        Settings.LogQueueSettings s = settings();
        if (tune != null) {
            tune.accept(s);
        }
        return new LogQueueForwarder(s, publisher, false, sleeper.clock, sleeper);
    }

    private static LoggingEvent event(String message, String loggerName) {
        LoggerContext ctx = new LoggerContext();
        Logger logger = ctx.getLogger(loggerName);
        return new LoggingEvent("fqcn", logger, Level.INFO, message, null, null);
    }

    private static LoggingEvent eventWithRequestId(String message, String rid) {
        LoggingEvent e = event(message, "agent_base.x");
        e.setMDCPropertyMap(Map.of("request_id", rid));
        return e;
    }

    private static List<JsonNode> pump(LogQueueForwarder forwarder, FakePublisher publisher) throws Exception {
        int guard = 0;
        while (forwarder.stats().pending() > 0 && guard++ < 100) {
            assertTrue(forwarder.runOnce());
        }
        List<JsonNode> out = new ArrayList<>();
        for (String line : publisher.shipped) {
            out.add(MAPPER.readTree(line));
        }
        return out;
    }

    @Test
    void shipCarriesCallerRequestId() throws Exception {
        FakePublisher publisher = new FakePublisher();
        FakeClock clock = new FakeClock();
        LogQueueForwarder forwarder = make(publisher, new FakeSleeper(clock), null);
        ((LogQueueAppender) forwarder.appender()).append(eventWithRequestId("hello", "rid-1"));
        ((LogQueueAppender) forwarder.appender()).append(event("hello", "agent_base.x"));
        List<JsonNode> shipped = pump(forwarder, publisher);
        assertEquals("rid-1", shipped.get(0).get("request_id").asText());
        assertEquals("-", shipped.get(1).get("request_id").asText());
    }

    @Test
    void shipPayloadFields() throws Exception {
        LoggingEvent e = eventWithRequestId("hello", "rid-1");
        String line = ShipFormatter.format(e);
        JsonNode payload = MAPPER.readTree(line);
        assertEquals("INFO", payload.get("level").asText());
        assertEquals("agent_base.x", payload.get("logger").asText());
        assertEquals("rid-1", payload.get("request_id").asText());
        assertEquals("-", payload.get("trace_id").asText());
        assertEquals("-", payload.get("thread_id").asText());
        assertEquals("-", payload.get("user_id").asText());
        assertEquals("hello", payload.get("message").asText());
        assertEquals(InetAddress.getLocalHost().getHostName(), payload.get("host").asText());
        assertEquals(ProcessHandle.current().pid(), payload.get("pid").asLong());
        assertFalse(payload.has("exc_info"));
        assertTrue(payload.has("ts"));
    }

    @Test
    void shipTruncatesOverlongFields() throws Exception {
        String line = ShipFormatter.format(event("x".repeat(70_000), "agent_base.x"));
        JsonNode payload = MAPPER.readTree(line);
        assertEquals(ShipFormatter.FIELD_MAX_CHARS + ShipFormatter.TRUNCATED_MARK.length(),
                payload.get("message").asText().length());
        assertTrue(payload.get("message").asText().endsWith(ShipFormatter.TRUNCATED_MARK));
        assertFalse(line.contains("\n"));

        LoggingEvent failing = new LoggingEvent("fqcn", new LoggerContext().getLogger("m"),
                Level.ERROR, "failed", new IllegalArgumentException("b".repeat(70_000)), null);
        JsonNode excPayload = MAPPER.readTree(ShipFormatter.format(failing));
        assertTrue(excPayload.get("exc_info").asText().contains("IllegalArgumentException"));
        assertTrue(excPayload.get("exc_info").asText().endsWith(ShipFormatter.TRUNCATED_MARK));

        JsonNode exact = MAPPER.readTree(ShipFormatter.format(event("y".repeat(ShipFormatter.FIELD_MAX_CHARS), "agent_base.x")));
        assertEquals("y".repeat(ShipFormatter.FIELD_MAX_CHARS), exact.get("message").asText());
    }

    @Test
    void shipLineIsAlwaysUtf8Encodable() throws Exception {
        String line = ShipFormatter.format(event("bad path: C:\\bad\uD800name", "agent_base.x"));
        line.getBytes(StandardCharsets.UTF_8);
        assertTrue(line.contains("\\ud800"), line);
        JsonNode payload = MAPPER.readTree(line);
        assertTrue(payload.get("message").asText().contains("bad path"));
        assertEquals(ShipFormatter.format(event("中文 OK", "agent_base.x")),
                ShipFormatter.format(event("中文 OK", "agent_base.x")));
    }

    @Test
    void queueFullDropsWithoutRaising() {
        FakePublisher publisher = new FakePublisher();
        FakeClock clock = new FakeClock();
        LogQueueForwarder forwarder = make(publisher, new FakeSleeper(clock), s -> s.queueSize = 1);
        forwarder.offer("a");
        forwarder.offer("b");
        LogQueueStats stats = forwarder.stats();
        assertEquals(1, stats.dropped());
        assertEquals(1, stats.pending());
    }

    @Test
    void ownRecordsAreNotShipped() {
        FakePublisher publisher = new FakePublisher();
        LogQueueForwarder forwarder = make(publisher, new FakeSleeper(new FakeClock()), null);
        LogQueueAppender appender = (LogQueueAppender) forwarder.appender();
        appender.append(event("own", "agent_base.logqueue"));
        appender.append(event("child", "agent_base.logqueue.child"));
        appender.append(event("other", "agent_base.logqueue_other"));
        assertEquals(1, forwarder.stats().pending());
    }

    @Test
    void emitSwallowsFormattingErrors() {
        FakePublisher publisher = new FakePublisher();
        LogQueueForwarder forwarder = make(publisher, new FakeSleeper(new FakeClock()), null);
        ILoggingEvent broken = Mockito.mock(ILoggingEvent.class);
        Mockito.when(broken.getLoggerName()).thenReturn("agent_base.x");
        Mockito.when(broken.getFormattedMessage()).thenThrow(new RuntimeException("boom"));
        ((LogQueueAppender) forwarder.appender()).append(broken);
        LogQueueStats stats = forwarder.stats();
        assertEquals(1, stats.dropped());
        assertEquals(0, stats.pending());
    }

    @Test
    void batchesByCount() throws Exception {
        FakePublisher publisher = new FakePublisher();
        LogQueueForwarder forwarder = make(publisher, new FakeSleeper(new FakeClock()), s -> s.batchSize = 3);
        for (int i = 0; i < 5; i++) {
            forwarder.offer(String.valueOf(i));
        }
        assertTrue(forwarder.runOnce());
        assertTrue(forwarder.runOnce());
        assertEquals(List.of(3, 2), publisher.batches.stream().map(List::size).toList());
        assertEquals(List.of("0", "1", "2", "3", "4"), publisher.shipped);
    }

    @Test
    void publishFailureKeepsBatchForRetry() {
        FakePublisher publisher = new FakePublisher();
        publisher.publishFailures = 1;
        FakeSleeper sleeper = new FakeSleeper(new FakeClock());
        LogQueueForwarder forwarder = make(publisher, sleeper, null);
        forwarder.offer("a");
        forwarder.offer("b");
        assertTrue(forwarder.runOnce());
        assertEquals("error", forwarder.health());
        LogQueueStats stats = forwarder.stats();
        assertEquals(1, stats.failures());
        assertEquals(0, stats.published());
        assertEquals(2, stats.pending());
        assertEquals(List.of(1.0), sleeper.delays);
        assertTrue(forwarder.runOnce());
        assertEquals(List.of(List.of("a", "b")), publisher.batches);
        assertEquals("ok", forwarder.health());
        assertEquals(2, forwarder.stats().published());
    }

    @Test
    void connectFailureDoesNotRaise() {
        FakePublisher publisher = new FakePublisher();
        publisher.connectFailures = 2;
        FakeSleeper sleeper = new FakeSleeper(new FakeClock());
        LogQueueForwarder forwarder = make(publisher, sleeper, null);
        assertTrue(forwarder.runOnce());
        assertEquals("error", forwarder.health());
        assertTrue(forwarder.runOnce());
        assertEquals("error", forwarder.health());
        assertEquals(List.of(1.0, 2.0), sleeper.delays);
        assertEquals(0, publisher.publishCalls);
        assertTrue(forwarder.runOnce());
        assertEquals("ok", forwarder.health());
        assertEquals(3, publisher.connectCalls);
    }

    @Test
    void idleKeepalive() {
        FakePublisher publisher = new FakePublisher();
        LogQueueForwarder forwarder = make(publisher, new FakeSleeper(new FakeClock()),
                s -> s.flushIntervalSeconds = 0.001);
        assertTrue(forwarder.runOnce());
        assertEquals(1, publisher.keepaliveCalls);
        assertEquals(0, publisher.publishCalls);
    }

    @Test
    void keepaliveFailureMarksDisconnectedAndReconnects() {
        FakePublisher publisher = new FakePublisher();
        publisher.keepaliveError = new RuntimeException("heartbeat timeout");
        FakeSleeper sleeper = new FakeSleeper(new FakeClock());
        LogQueueForwarder forwarder = make(publisher, sleeper, s -> s.flushIntervalSeconds = 0.001);
        forwarder.runOnce();
        assertEquals("error", forwarder.health());
        assertEquals(List.of(1.0), sleeper.delays);
        publisher.keepaliveError = null;
        forwarder.runOnce();
        assertEquals("ok", forwarder.health());
        assertEquals(2, publisher.connectCalls);
    }

    @Test
    void closeDrainsQueue() {
        FakePublisher publisher = new FakePublisher();
        LogQueueForwarder forwarder = make(publisher, new FakeSleeper(new FakeClock()), s -> s.batchSize = 2);
        for (int i = 0; i < 3; i++) {
            forwarder.offer(String.valueOf(i));
        }
        forwarder.close();
        assertTrue(forwarder.isClosed());
        int guard = 0;
        while (forwarder.runOnce() && guard++ < 20) {
            // drain
        }
        assertEquals(List.of("0", "1", "2"), publisher.shipped);
        assertEquals(List.of(2, 1), publisher.batches.stream().map(List::size).toList());
        assertTrue(publisher.closed);
    }

    @Test
    void closeGivesUpAfterDrainTimeout() {
        FakePublisher publisher = new FakePublisher();
        publisher.connectFailures = 1_000_000;
        FakeSleeper sleeper = new FakeSleeper(new FakeClock());
        LogQueueForwarder forwarder = make(publisher, sleeper, s -> s.drainTimeoutSeconds = 5.0);
        forwarder.offer("x");
        forwarder.close();
        int rounds = 0;
        while (forwarder.runOnce()) {
            rounds++;
            assertTrue(rounds < 50);
        }
        assertEquals(List.of(1.0, 2.0), sleeper.delays.subList(0, 2));
        double total = sleeper.delays.stream().mapToDouble(Double::doubleValue).sum();
        assertTrue(total >= 5.0 && total <= 5.0 + LogQueueForwarder.CLOCK_GRID_SECONDS,
                "total=" + total);
        assertEquals(3, rounds);
        assertTrue(publisher.shipped.isEmpty());
        assertTrue(publisher.closed);
    }

    @Test
    void closedHandlerIgnoresRecords() {
        FakePublisher publisher = new FakePublisher();
        LogQueueForwarder forwarder = make(publisher, new FakeSleeper(new FakeClock()), null);
        forwarder.close();
        ((LogQueueAppender) forwarder.appender()).append(event("hello", "agent_base.x"));
        assertEquals(0, forwarder.stats().pending());
    }

    @Test
    void disabledBuildsNothing() {
        assertNull(LogQueueForwarders.build(settings()));
        assertNull(LogQueueForwarders.build(settings(), new FakePublisher()));
    }

    @Test
    void enabledBuildWiresPublisher() {
        Settings.LogQueueSettings s = settings();
        s.enabled = true;
        LogQueueForwarder forwarder = LogQueueForwarders.build(s, new FakePublisher());
        assertNotNull(forwarder);
        assertEquals(LogQueueForwarder.HANDLER_NAME, forwarder.appender().getName());
        forwarder.close();
    }

    @Test
    void backoffDoublesCapsAndResets() {
        FakePublisher publisher = new FakePublisher();
        publisher.connectFailures = 6;
        FakeSleeper sleeper = new FakeSleeper(new FakeClock());
        LogQueueForwarder forwarder = make(publisher, sleeper, s -> s.reconnectMaxSeconds = 5.0);
        for (int i = 0; i < 6; i++) {
            forwarder.runOnce();
        }
        assertEquals(List.of(1.0, 2.0, 4.0, 5.0, 5.0, 5.0), sleeper.delays);
        assertTrue(forwarder.runOnce());
        assertEquals(7, publisher.connectCalls);
        publisher.publishFailures = 1;
        forwarder.offer("x");
        forwarder.runOnce();
        assertEquals(1.0, sleeper.delays.get(sleeper.delays.size() - 1));
    }

    @Test
    void warningsAreRateLimited() {
        Logger logger = (Logger) LoggerFactory.getLogger(LogQueueForwarder.HANDLER_NAME);
        Level previousLevel = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.WARN);
        try {
            FakePublisher publisher = new FakePublisher();
            publisher.connectFailures = 10;
            FakeClock clock = new FakeClock();
            FakeSleeper sleeper = new FakeSleeper(clock);
            sleeper.advance = false;
            LogQueueForwarder forwarder = make(publisher, sleeper, null);
            for (int i = 0; i < 5; i++) {
                forwarder.runOnce();
            }
            assertEquals(1, appender.list.size());
            clock.now += (long) (LogQueueForwarder.WARN_INTERVAL_SECONDS * 1_000_000_000L);
            forwarder.runOnce();
            assertEquals(2, appender.list.size());
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
        }
    }

    @Test
    void connectWarningHasHostPortOnly() {
        Logger logger = (Logger) LoggerFactory.getLogger(LogQueueForwarder.HANDLER_NAME);
        Level previousLevel = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.WARN);
        try {
            FakePublisher publisher = new FakePublisher();
            publisher.connectFailures = 1;
            LogQueueForwarder forwarder = make(publisher, new FakeSleeper(new FakeClock()), s -> {
                s.url = io.github.paopaonb666.agentbase.core.config.Secret
                        .of("amqp://agentbase:top-secret@127.0.0.1:5672/%2F");
            });
            forwarder.runOnce();
            assertEquals(1, appender.list.size());
            String message = appender.list.get(0).getFormattedMessage();
            assertTrue(message.contains("127.0.0.1:5672"), message);
            assertTrue(message.contains("RuntimeException"), message);
            for (String secret : new String[]{"top-secret", "agentbase", "amqp://", "connection refused"}) {
                assertFalse(message.contains(secret), message);
            }
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
        }
    }

    @Test
    void metricsRenderingAndDepthCache() {
        FakePublisher publisher = new FakePublisher();
        publisher.publishFailures = 1;
        publisher.depth = 5;
        LogQueueForwarder forwarder = make(publisher, new FakeSleeper(new FakeClock()), s -> {
            s.queueSize = 1;
            s.flushIntervalSeconds = 0.001;
        });
        forwarder.offer("a");
        forwarder.offer("dropped");
        forwarder.runOnce();
        forwarder.runOnce();
        assertEquals("""
                log_queue_published_total 1
                log_queue_dropped_total 1
                log_queue_publish_failures_total 1
                log_queue_pending 0
                log_queue_ready 5
                """, forwarder.renderMetrics(true));
        forwarder.refreshDepth();
        assertEquals("""
                log_queue_published_total 1
                log_queue_dropped_total 1
                log_queue_publish_failures_total 1
                log_queue_pending 0
                log_queue_ready 5
                """, forwarder.renderMetrics(false));
    }

    @Test
    void backgroundThreadShipsAndStops() throws Exception {
        FakePublisher publisher = new FakePublisher();
        Settings.LogQueueSettings s = settings();
        s.flushIntervalSeconds = 0.01;
        s.drainTimeoutSeconds = 2.0;
        LogQueueForwarder forwarder = new LogQueueForwarder(s, publisher, true, System::nanoTime, null);
        try {
            ((LogQueueAppender) forwarder.appender()).append(eventWithRequestId("from-thread", "rid-thread"));
            long deadline = System.nanoTime() + 3_000_000_000L;
            while (publisher.shipped.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertFalse(publisher.shipped.isEmpty());
            assertEquals("rid-thread", MAPPER.readTree(publisher.shipped.get(0)).get("request_id").asText());
        } finally {
            forwarder.close();
        }
        assertTrue(publisher.closed);
    }
}
