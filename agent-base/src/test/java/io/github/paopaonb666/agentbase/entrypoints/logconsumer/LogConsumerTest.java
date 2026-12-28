package io.github.paopaonb666.agentbase.entrypoints.logconsumer;

import io.github.paopaonb666.agentbase.extensions.logqueue.LogQueueError;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 日志消费循环与 JSONL 落盘（ADR-015）：确认/重投、写失败上限、保留清理与重连。 */
class LogConsumerTest {

    private static final String TS = "2026-12-21T10:32:01+0800";

    private static final class StopLoop extends Error {
    }

    @FunctionalInterface
    interface OpenFn {
        void open() throws Exception;
    }

    @FunctionalInterface
    interface FetchFn {
        List<Message> fetch(double timeoutSeconds) throws Exception;
    }

    static final class FakeSource implements MessageSource {
        final Deque<List<Message>> batches = new ArrayDeque<>();
        final List<Long> acked = new ArrayList<>();
        final List<Long> nacked = new ArrayList<>();
        int openCalls;
        int fetchCalls;
        int openFailures;
        boolean closed;
        OpenFn openFn;
        FetchFn fetchFn;

        FakeSource(List<List<Message>> batches) {
            this.batches.addAll(batches);
        }

        @Override
        public void open() throws Exception {
            openCalls++;
            if (openFn != null) {
                openFn.open();
                return;
            }
            if (openFailures > 0) {
                openFailures--;
                throw new RuntimeException("fake broker: not up yet");
            }
        }

        @Override
        public List<Message> fetch(double timeoutSeconds) throws Exception {
            fetchCalls++;
            if (fetchFn != null) {
                return fetchFn.fetch(timeoutSeconds);
            }
            List<Message> next = batches.poll();
            return next == null ? List.of() : next;
        }

        @Override
        public void ack(List<Message> messages) {
            for (Message m : messages) {
                acked.add(m.deliveryTag());
            }
        }

        @Override
        public void nack(List<Message> messages) {
            for (Message m : messages) {
                nacked.add(m.deliveryTag());
            }
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    static final class MemorySink implements LogSink {
        final List<String> lines = new ArrayList<>();
        IOException error;

        @Override
        public void write(List<String> batch) throws IOException {
            if (error != null) {
                throw error;
            }
            lines.addAll(batch);
        }
    }

    private static Message msg(long tag) {
        String body = "{\"ts\":\"" + TS + "\",\"level\":\"INFO\",\"logger\":\"agent_base.x\","
                + "\"request_id\":\"rid-" + tag + "\",\"message\":\"m" + tag + "\"}";
        return new Message(tag, body);
    }

    private static List<String> bodies(long... tags) {
        List<String> out = new ArrayList<>();
        for (long tag : tags) {
            out.add(msg(tag).body());
        }
        return out;
    }

    private static List<String> lines(long... tags) {
        List<String> out = new ArrayList<>();
        for (long tag : tags) {
            out.add(TS + " INFO [rid-" + tag + "] agent_base.x: m" + tag);
        }
        return out;
    }

    @Test
    void consumerWritesInOrderAndAcksPerBatch() throws Exception {
        FakeSource source = new FakeSource(List.of(List.of(msg(1), msg(2)), List.of(msg(3))));
        MemorySink sink = new MemorySink();
        List<String> printed = new ArrayList<>();
        LogConsumer consumer = new LogConsumer(source, sink, 100, printed::add);
        assertEquals(3, consumer.run(3));
        assertEquals(bodies(1, 2, 3), sink.lines);
        assertEquals(List.of(1L, 2L, 3L), source.acked);
        assertTrue(source.nacked.isEmpty());
        assertEquals(lines(1, 2, 3), printed);
    }

    @Test
    void consumerRequeuesWholeBatchWhenWriteFails() throws Exception {
        MemorySink sink = new MemorySink();
        sink.error = new IOException("disk full");
        FakeSource source = new FakeSource(List.of());
        List<String> printed = new ArrayList<>();
        LogConsumer consumer = new LogConsumer(source, sink, 100, printed::add);
        assertEquals("requeued", consumer.handle(List.of(msg(1), msg(2))));
        assertEquals(List.of(1L, 2L), source.nacked);
        assertTrue(source.acked.isEmpty());
        assertTrue(sink.lines.isEmpty());
        assertTrue(printed.isEmpty());
    }

    @Test
    void consumerRetriesRequeuedBatchAfterWriteFailure(@TempDir Path tmp) throws Exception {
        JsonlSink sink = new JsonlSink(tmp);
        FakeSource source = new FakeSource(List.of(List.of(msg(1), msg(2)), List.of(msg(1), msg(2))));
        int[] attempts = {0};
        LogSink flaky = lines -> {
            attempts[0]++;
            if (attempts[0] == 1) {
                throw new IOException("disk full");
            }
            sink.write(lines);
        };
        List<Double> sleeps = new ArrayList<>();
        LogConsumer consumer = new LogConsumer(source, flaky, 100, null, 2.0, 1.0,
                sleeps::add, 5);
        assertEquals(2, consumer.run(2));
        assertEquals(List.of(1.0), sleeps);
        assertEquals(List.of(1L, 2L), source.nacked);
        assertEquals(List.of(1L, 2L), source.acked);
        String written = Files.readString(sink.pathFor(), StandardCharsets.UTF_8);
        assertEquals(String.join("\n", bodies(1, 2)) + "\n", written);
    }

    @Test
    void consumerWritesNonJsonAsIsAndAcks() throws Exception {
        FakeSource source = new FakeSource(List.of(
                List.of(new Message(7, "not json at all")),
                List.of(new Message(8, "[1, 2]"))));
        MemorySink sink = new MemorySink();
        List<String> printed = new ArrayList<>();
        assertEquals(2, new LogConsumer(source, sink, 100, printed::add).run(2));
        assertEquals(List.of("not json at all", "[1, 2]"), sink.lines);
        assertEquals(List.of(7L, 8L), source.acked);
        assertEquals(List.of("not json at all", "[1, 2]"), printed);
    }

    @Test
    void formatLineParsesAndFallsBack() {
        assertEquals(TS + " INFO [rid-4] agent_base.x: m4", LogConsumer.formatLine(msg(4).body()));
        assertEquals("{broken", LogConsumer.formatLine("{broken"));
        assertEquals("42", LogConsumer.formatLine("42"));
        assertEquals("t L [r] l: m", LogConsumer.formatLine(
                "{\"ts\":\"t\",\"level\":\"L\",\"request_id\":\"r\",\"logger\":\"l\",\"message\":\"m\"}"));
    }

    @Test
    void continuousModeReconnectsAfterConnectionLoss() {
        FakeSource source = new FakeSource(List.of(List.of(msg(1)), List.of(msg(2)), List.of(msg(3))));
        int[] step = {0};
        source.fetchFn = timeout -> {
            step[0]++;
            if (step[0] == 2 || step[0] == 4) {
                throw new RuntimeException("connection reset by peer");
            }
            if (step[0] == 6) {
                throw new StopLoop();
            }
            return source.batches.poll();
        };
        MemorySink sink = new MemorySink();
        List<Double> sleeps = new ArrayList<>();
        LogConsumer consumer = new LogConsumer(source, sink, 100, null, 2.0, 1.0, sleeps::add, 5);
        assertThrows(StopLoop.class, () -> consumer.run(null));
        assertEquals(bodies(1, 2, 3), sink.lines);
        assertEquals(3, source.openCalls);
        assertEquals(List.of(1.0, 1.0), sleeps);
    }

    @Test
    void backoffCapsAt30Seconds() {
        FakeSource source = new FakeSource(List.of());
        int[] calls = {0};
        source.fetchFn = timeout -> {
            calls[0]++;
            if (calls[0] <= 6) {
                throw new RuntimeException("down");
            }
            throw new StopLoop();
        };
        List<Double> sleeps = new ArrayList<>();
        LogConsumer consumer = new LogConsumer(source, new MemorySink(), 100, null, 2.0, 1.0, sleeps::add, 5);
        assertThrows(StopLoop.class, () -> consumer.run(null));
        assertEquals(List.of(1.0, 2.0, 4.0, 8.0, 16.0, 30.0), sleeps);
    }

    @Test
    void continuousModeSurvivesBrokerNotUpYet() {
        FakeSource source = new FakeSource(List.of(List.of(msg(1)), List.of(msg(2))));
        source.openFailures = 3;
        source.fetchFn = timeout -> {
            if (source.acked.size() == 2) {
                throw new StopLoop();
            }
            return source.batches.poll();
        };
        MemorySink sink = new MemorySink();
        List<Double> sleeps = new ArrayList<>();
        LogConsumer consumer = new LogConsumer(source, sink, 100, null, 2.0, 1.0, sleeps::add, 5);
        assertThrows(StopLoop.class, () -> consumer.run(null));
        assertEquals(4, source.openCalls);
        assertEquals(List.of(1.0, 2.0, 4.0), sleeps);
        assertEquals(bodies(1, 2), sink.lines);
    }

    @Test
    void continuousModeSurvivesFailedReconnect() {
        FakeSource source = new FakeSource(List.of(List.of(msg(1)), List.of(msg(2))));
        boolean[] dropped = {false};
        source.fetchFn = timeout -> {
            if (source.acked.size() == 2) {
                throw new StopLoop();
            }
            if (source.acked.size() == 1 && !dropped[0]) {
                dropped[0] = true;
                source.openFailures = 1;
                throw new RuntimeException("broker stopped");
            }
            return source.batches.poll();
        };
        MemorySink sink = new MemorySink();
        List<Double> sleeps = new ArrayList<>();
        LogConsumer consumer = new LogConsumer(source, sink, 100, null, 2.0, 1.0, sleeps::add, 5);
        assertThrows(StopLoop.class, () -> consumer.run(null));
        assertEquals(3, source.openCalls);
        assertEquals(List.of(1.0, 2.0), sleeps);
        assertEquals(bodies(1, 2), sink.lines);
    }

    @Test
    void onceModeFailsFastWhenBrokerNotUp() {
        FakeSource source = new FakeSource(List.of());
        source.openFailures = 1;
        List<Double> sleeps = new ArrayList<>();
        LogConsumer consumer = new LogConsumer(source, new MemorySink(), 100, null, 2.0, 1.0, sleeps::add, 5);
        assertThrows(RuntimeException.class, () -> consumer.run(1));
        assertEquals(1, source.openCalls);
        assertTrue(sleeps.isEmpty());
    }

    @Test
    void continuousModeDoesNotRetryConfigurationErrors() {
        FakeSource source = new FakeSource(List.of());
        source.openFn = () -> {
            throw new LogQueueError("missing client");
        };
        List<Double> sleeps = new ArrayList<>();
        LogConsumer consumer = new LogConsumer(source, new MemorySink(), 100, null, 2.0, 1.0, sleeps::add, 5);
        assertThrows(LogQueueError.class, () -> consumer.run(null));
        assertTrue(sleeps.isEmpty());
        assertEquals(0, source.fetchCalls);
    }

    @Test
    void onceModePropagatesErrors() {
        FakeSource source = new FakeSource(List.of());
        source.fetchFn = timeout -> {
            throw new RuntimeException("down");
        };
        List<Double> sleeps = new ArrayList<>();
        LogConsumer consumer = new LogConsumer(source, new MemorySink(), 100, null, 2.0, 1.0, sleeps::add, 5);
        assertThrows(RuntimeException.class, () -> consumer.run(5));
        assertTrue(sleeps.isEmpty());
    }

    @Test
    void closeIsIdempotent() {
        FakeSource source = new FakeSource(List.of());
        LogConsumer consumer = new LogConsumer(source, new MemorySink(), 100, null);
        consumer.close();
        consumer.close();
        assertTrue(source.closed);
    }

    @Test
    void jsonlSinkAppendsByLocalDate(@TempDir Path tmp) throws Exception {
        JsonlSink sink = new JsonlSink(tmp);
        assertEquals(tmp, sink.directory());
        assertTrue(sink.pathFor().getFileName().toString().startsWith("agent-base-"));
        sink.write(List.of("a\n", "b"));
        sink.write(List.of("c"));
        assertEquals("a\nb\nc\n", Files.readString(sink.pathFor(), StandardCharsets.UTF_8));
    }

    @Test
    void jsonlSinkNeverFailsOnEncoding(@TempDir Path tmp) throws Exception {
        JsonlSink sink = new JsonlSink(tmp);
        sink.write(List.of("lone\uD800surrogate", "中文 OK"));
        assertEquals("lone\\ud800surrogate\n中文 OK\n",
                Files.readString(sink.pathFor(), StandardCharsets.UTF_8));
    }

    @Test
    void jsonlSinkCleanupRemovesOldFiles(@TempDir Path tmp) throws Exception {
        Path old = tmp.resolve("agent-base-20200101.jsonl");
        Path keep = tmp.resolve("agent-base-20261226.jsonl");
        Path other = tmp.resolve("notes.txt");
        Files.writeString(old, "old", StandardCharsets.UTF_8);
        Files.writeString(keep, "keep", StandardCharsets.UTF_8);
        Files.writeString(other, "x", StandardCharsets.UTF_8);
        JsonlSink sink = new JsonlSink(tmp, 30);
        assertEquals(1, sink.cleanup(LocalDate.of(2026, 12, 27)));
        assertFalse(Files.exists(old));
        assertTrue(Files.exists(keep));
        assertTrue(Files.exists(other));
        assertEquals(0, new JsonlSink(tmp, 0).cleanup(LocalDate.of(2026, 12, 27)));
    }

    @Test
    void consumerDropsMessageAfterMaxWriteFailures() throws Exception {
        MemorySink sink = new MemorySink();
        sink.error = new IOException("disk full");
        FakeSource source = new FakeSource(List.of());
        LogConsumer consumer = new LogConsumer(source, sink, 100, null, 2.0, 1.0, d -> {}, 2);
        assertEquals("requeued", consumer.handle(List.of(msg(1))));
        assertEquals(List.of(1L), source.nacked);
        assertTrue(source.acked.isEmpty());
        assertEquals("dropped", consumer.handle(List.of(msg(1))));
        assertEquals(List.of(1L), source.acked);
        assertEquals(List.of(1L), source.nacked);
    }

    @Test
    void consumerRetryCountSurvivesRedeliveryWithNewTag() throws Exception {
        MemorySink sink = new MemorySink();
        sink.error = new IOException("disk full");
        FakeSource source = new FakeSource(List.of());
        LogConsumer consumer = new LogConsumer(source, sink, 100, null, 2.0, 1.0, d -> {}, 2);
        String body = msg(1).body();
        assertEquals("requeued", consumer.handle(List.of(new Message(10, body, "stable-id"))));
        assertEquals("dropped", consumer.handle(List.of(new Message(11, body, "stable-id"))));
        assertEquals(List.of(11L), source.acked);
        assertEquals(List.of(10L), source.nacked);
    }

    @Test
    void consumerRunCountsDroppedAsProcessed() throws Exception {
        MemorySink sink = new MemorySink();
        sink.error = new IOException("disk full");
        FakeSource source = new FakeSource(List.of(List.of(msg(1)), List.of(msg(1))));
        List<Double> sleeps = new ArrayList<>();
        LogConsumer consumer = new LogConsumer(source, sink, 100, null, 2.0, 0.0, sleeps::add, 2);
        assertEquals(1, consumer.run(1));
        assertEquals(List.of(1L), source.nacked);
        assertEquals(List.of(1L), source.acked);
        assertEquals(List.of(0.0), sleeps);
    }
}
