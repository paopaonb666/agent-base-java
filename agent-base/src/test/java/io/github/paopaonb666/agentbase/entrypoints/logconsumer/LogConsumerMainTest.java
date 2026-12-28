package io.github.paopaonb666.agentbase.entrypoints.logconsumer;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.extensions.logqueue.LogQueueError;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 日志消费 CLI（ADR-015）：--once/--quiet/批大小/错误码与凭据不泄露。 */
class LogConsumerMainTest {

    private static final String TS = "2026-12-21T10:32:01+0800";

    private static Message msg(long tag) {
        String body = "{\"ts\":\"" + TS + "\",\"level\":\"INFO\",\"logger\":\"agent_base.x\","
                + "\"request_id\":\"rid-" + tag + "\",\"message\":\"m" + tag + "\"}";
        return new Message(tag, body);
    }

    private static Settings settings(String... pairs) {
        Map<String, String> env = new java.util.LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            env.put(pairs[i], pairs[i + 1]);
        }
        return Settings.load(env, null);
    }

    private static String[] runCaptured(Settings settings, LogConsumerMain.SourceFactory factory, String... args) {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        try {
            int exit = LogConsumerMain.run(args, settings, factory);
            return new String[]{String.valueOf(exit),
                    out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8)};
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
    }

    @Test
    void onceProcessesTwoAndExitsZero(@TempDir Path tmp) throws Exception {
        LogConsumerTest.FakeSource source = new LogConsumerTest.FakeSource(List.of(
                List.of(msg(1), msg(2), msg(3))));
        int[] batchSize = {0};
        String[] r = runCaptured(settings(), (s, bs) -> {
            batchSize[0] = bs;
            return source;
        }, "--out", tmp.toString(), "--once", "2");
        assertEquals("0", r[0], r[2]);
        assertEquals(2, batchSize[0]);
        assertEquals(List.of(1L, 2L), source.acked);
        List<String> written = Files.readAllLines(new JsonlSink(tmp).pathFor(), StandardCharsets.UTF_8);
        assertEquals(List.of(msg(1).body(), msg(2).body()), written);
        assertEquals(TS + " INFO [rid-1] agent_base.x: m1\n" + TS + " INFO [rid-2] agent_base.x: m2\n",
                r[1].replace("\r\n", "\n"));
    }

    @Test
    void quietWritesWithoutPrinting(@TempDir Path tmp) throws Exception {
        LogConsumerTest.FakeSource source = new LogConsumerTest.FakeSource(List.of(List.of(msg(1))));
        String[] r = runCaptured(settings(), (s, bs) -> source,
                "--out", tmp.toString(), "--once", "1", "--quiet");
        assertEquals("0", r[0], r[2]);
        assertEquals("", r[1]);
        assertEquals(msg(1).body() + "\n", Files.readString(new JsonlSink(tmp).pathFor(), StandardCharsets.UTF_8));
    }

    @Test
    void defaultsBatchSize100AndHelp(@TempDir Path tmp) {
        LogConsumerTest.FakeSource source = new LogConsumerTest.FakeSource(List.of());
        source.fetchFn = timeout -> {
            throw new InterruptedException("stop");
        };
        int[] batchSize = {0};
        String[] r = runCaptured(settings(), (s, bs) -> {
            batchSize[0] = bs;
            return source;
        }, "--out", tmp.toString());
        assertEquals("0", r[0], r[2]);
        assertEquals(100, batchSize[0]);

        String[] help = runCaptured(settings(), (s, bs) -> source, "--help");
        assertEquals("0", help[0]);
        assertTrue(help[1].contains("--batch-size"));
        assertTrue(help[1].contains("--out"));
    }

    @Test
    void returnsZeroOnInterrupted(@TempDir Path tmp) {
        LogConsumerTest.FakeSource source = new LogConsumerTest.FakeSource(List.of());
        source.fetchFn = timeout -> {
            throw new InterruptedException("stop");
        };
        String[] r = runCaptured(settings(), (s, bs) -> source, "--out", tmp.toString());
        assertEquals("0", r[0], r[2]);
    }

    @Test
    void unreachableBrokerFailsWithoutLeakingCredentials(@TempDir Path tmp) {
        LogConsumerTest.FakeSource source = new LogConsumerTest.FakeSource(List.of());
        source.openFn = () -> {
            throw new RuntimeException("connection refused top-secret");
        };
        Settings s = settings("LOG_QUEUE_URL", "amqp://agentbase:top-secret@127.0.0.1:5672/%2F");
        String[] r = runCaptured(s, (st, bs) -> source, "--out", tmp.toString(), "--once", "1");
        assertEquals("1", r[0]);
        assertTrue(r[2].contains("127.0.0.1:5672"), r[2]);
        assertTrue(r[2].contains("RuntimeException"), r[2]);
        assertFalse(r[2].contains("top-secret"), r[2]);
        assertFalse(r[2].contains("agentbase"), r[2]);
    }

    @Test
    void reportsUnwritableOutputDir(@TempDir Path tmp) throws Exception {
        Path blocked = tmp.resolve("not-a-dir");
        Files.writeString(blocked, "file", StandardCharsets.UTF_8);
        String[] r = runCaptured(settings(), (s, bs) -> new LogConsumerTest.FakeSource(List.of()),
                "--out", blocked.resolve("logs").toString());
        assertEquals("2", r[0]);
        assertTrue(r[2].contains("cannot create output directory"), r[2]);
    }

    @Test
    void rejectsNonPositiveCounts(@TempDir Path tmp) {
        for (String flag : new String[]{"--batch-size", "--once", "--max-write-failures"}) {
            String[] r = runCaptured(settings(), (s, bs) -> new LogConsumerTest.FakeSource(List.of()),
                    "--out", tmp.toString(), flag, "0");
            assertEquals("2", r[0], flag);
            assertTrue(r[2].contains("expected a positive integer"), r[2]);
        }
    }

    @Test
    void configurationErrorFromSourceReturnsTwo(@TempDir Path tmp) {
        LogConsumerTest.FakeSource source = new LogConsumerTest.FakeSource(List.of());
        source.openFn = () -> {
            throw new LogQueueError("missing client");
        };
        String[] r = runCaptured(settings(), (s, bs) -> source, "--out", tmp.toString());
        assertEquals("2", r[0]);
        assertTrue(r[2].contains("configuration error: missing client"), r[2]);
    }

    @Test
    void retentionCleanupRunsOnStart(@TempDir Path tmp) throws Exception {
        Path old = tmp.resolve("agent-base-20200101.jsonl");
        Files.writeString(old, "old", StandardCharsets.UTF_8);
        LogConsumerTest.FakeSource source = new LogConsumerTest.FakeSource(List.of(List.of(msg(1))));
        String[] r = runCaptured(settings("LOG_QUEUE_RETENTION_DAYS", "30"), (s, bs) -> source,
                "--out", tmp.toString(), "--once", "1", "--quiet");
        assertEquals("0", r[0], r[2]);
        assertFalse(Files.exists(old));
    }

    @Test
    void unknownArgumentExitsTwo(@TempDir Path tmp) {
        String[] r = runCaptured(settings(), (s, bs) -> new LogConsumerTest.FakeSource(List.of()),
                "--out", tmp.toString(), "--nope");
        assertEquals("2", r[0]);
        assertTrue(r[2].contains("unrecognized arguments"), r[2]);
    }
}
