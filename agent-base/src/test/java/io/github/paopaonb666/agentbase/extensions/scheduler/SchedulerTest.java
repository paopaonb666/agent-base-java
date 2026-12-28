package io.github.paopaonb666.agentbase.extensions.scheduler;

import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 事件触发器（ADR-007）测试：声明解析、调度计算、装配选择、循环执行与
 * 失败退避、手动触发、per-job 互斥与健康口径——对应 Python
 * {@code tests/test_scheduler.py}。
 */
class SchedulerTest {

    private static final AtomicInteger TYPE_SEQ = new AtomicInteger();

    private static String uniqueType(String prefix) {
        return prefix + "_" + TYPE_SEQ.incrementAndGet() + "_" + (System.nanoTime() % 100000);
    }

    private static AgentRuntime runtime() throws Exception {
        Constructor<AgentRuntime> ctor = AgentRuntime.class.getDeclaredConstructor(
                Settings.class, io.github.paopaonb666.agentbase.core.llm.ModelRuntime.class,
                Map.class, io.github.paopaonb666.agentbase.core.tools.ToolPool.class,
                io.github.paopaonb666.agentbase.core.graph.Checkpointer.class,
                io.github.paopaonb666.agentbase.extensions.toollog.ToolCallRecorder.class,
                io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileStore.class,
                io.github.paopaonb666.agentbase.core.AgentModule.MemoryServicePort.class,
                io.github.paopaonb666.agentbase.core.storage.CoreStore.class,
                io.github.paopaonb666.agentbase.core.AgentModule.PlanStorePort.class);
        ctor.setAccessible(true);
        return ctor.newInstance(Settings.load(Map.of("ENV", "development")), null, Map.of(),
                null, null, null, null, null, null, null);
    }

    private static Settings settings(Map<String, String> overrides) {
        return Settings.load(overrides, null);
    }

    // ── 声明解析 ────────────────────────────────────────────────────────

    @Test
    void parseJobsEmptyReturnsEmptyList() {
        assertTrue(Scheduler.parseJobs("").isEmpty());
        assertTrue(Scheduler.parseJobs("   ").isEmpty());
        assertTrue(Scheduler.parseJobs(null).isEmpty());
    }

    @Test
    void parseJobsValidPreservesOrderAndFields() {
        String json = """
                [
                  {"name":"nightly","type":"memory_nightly_capture",
                   "schedule":{"daily_at":"03:00"},"params":{"user_ids":["default"]}},
                  {"name":"tick","type":"noop","schedule":{"every_seconds":60}}
                ]
                """;
        List<SchedulerJob> jobs = Scheduler.parseJobs(json);
        assertEquals(List.of("nightly", "tick"),
                jobs.stream().map(SchedulerJob::name).toList());
        assertEquals(Map.of("daily_at", "03:00"), jobs.get(0).schedule());
        assertEquals(Map.of("user_ids", List.of("default")), jobs.get(0).params());
        assertEquals(Map.of("every_seconds", 60), jobs.get(1).schedule());
        assertTrue(jobs.get(1).params().isEmpty());
    }

    @Test
    void parseJobsRejectsBadDeclarations() {
        List<String> bad = List.of(
                "not-json",
                "{\"name\": \"x\"}",
                "[{\"type\":\"noop\",\"schedule\":{\"every_seconds\":1}}]",
                "[{\"name\":\"Bad\",\"type\":\"noop\",\"schedule\":{\"every_seconds\":1}}]",
                "[{\"name\":\"a\",\"type\":\"nope\",\"schedule\":{\"every_seconds\":1}}]",
                "[{\"name\":\"a\",\"type\":\"noop\"}]",
                "[{\"name\":\"a\",\"type\":\"noop\",\"schedule\":{\"every_seconds\":0}}]",
                "[{\"name\":\"a\",\"type\":\"noop\",\"schedule\":{\"daily_at\":\"25:00\"}}]",
                "[{\"name\":\"a\",\"type\":\"noop\",\"schedule\":{\"every_seconds\":5}},"
                        + "{\"name\":\"a\",\"type\":\"noop\",\"schedule\":{\"every_seconds\":5}}]",
                "[{\"name\":\"a\",\"type\":\"noop\",\"schedule\":{\"every_seconds\":5},\"params\":1}]",
                "[1]",
                "[{\"name\":\"a\",\"type\":\"noop\",\"schedule\":\"every 5s\"}]");
        for (String json : bad) {
            assertThrows(SchedulerError.class, () -> Scheduler.parseJobs(json), json);
        }
    }

    // ── 调度计算 ────────────────────────────────────────────────────────

    @Test
    void nextDelayIntervalAndDailyAt() {
        assertEquals(30.0, Scheduler.nextDelay(Map.of("every_seconds", 30), LocalDateTime.now()));
        LocalDateTime now = LocalDateTime.of(2026, 11, 1, 10, 0, 0);
        assertEquals(13.5 * 3600,
                Scheduler.nextDelay(Map.of("daily_at", "23:30"), now), 0.001);
        assertEquals(23 * 3600,
                Scheduler.nextDelay(Map.of("daily_at", "09:00"), now), 0.001);
        assertEquals(24 * 3600,
                Scheduler.nextDelay(Map.of("daily_at", "10:00"), now), 0.001);
    }

    // ── 装配选择 ────────────────────────────────────────────────────────

    @Test
    void buildSchedulerSelection() throws Exception {
        AgentRuntime rt = runtime();
        assertNull(Scheduler.build(settings(Map.of()), rt));
        assertNull(Scheduler.build(settings(Map.of(
                "SCHEDULER_ENABLED", "true")), rt));
        Scheduler built = Scheduler.build(settings(Map.of(
                "SCHEDULER_ENABLED", "true",
                "SCHEDULER_JOBS_JSON",
                "[{\"name\":\"t\",\"type\":\"noop\",\"schedule\":{\"every_seconds\":60}}]")), rt);
        assertNotNull(built);
        assertEquals(List.of("t"), built.jobs().stream().map(SchedulerJob::name).toList());
        assertThrows(SchedulerError.class, () -> Scheduler.build(settings(Map.of(
                "SCHEDULER_ENABLED", "true",
                "SCHEDULER_JOBS_JSON", "not-json")), rt));
    }

    // ── 调度器行为 ──────────────────────────────────────────────────────

    @Test
    void loopExecutesAndStatusRecovers() throws Exception {
        String type = uniqueType("counting");
        AtomicInteger calls = new AtomicInteger();
        JobRunners.register(type, (rt, params) -> {
            calls.incrementAndGet();
            return "ok";
        });
        Scheduler sched = new Scheduler(runtime(), List.of(new SchedulerJob(
                "c1", type, Map.of("every_seconds", 0.05), Map.of())));
        sched.start();
        try {
            long deadline = System.currentTimeMillis() + 3000;
            while (calls.get() < 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertTrue(calls.get() >= 2, "interval 任务应按周期执行");
            assertEquals("ok", sched.health());
            @SuppressWarnings("unchecked")
            Map<String, Object> state = (Map<String, Object>)
                    ((Map<String, Object>) sched.status().get("jobs")).get("c1");
            assertEquals("ok", state.get("last_outcome"));
            assertEquals(0, state.get("consecutive_failures"));
        } finally {
            sched.stop();
        }
    }

    @Test
    void failuresBackOffAndDegradeHealth() throws Exception {
        String type = uniqueType("failing");
        AtomicInteger calls = new AtomicInteger();
        JobRunners.register(type, (rt, params) -> {
            calls.incrementAndGet();
            throw new IllegalStateException("boom-" + calls.get());
        });
        Scheduler sched = new Scheduler(runtime(), List.of(new SchedulerJob(
                "f1", type, Map.of("every_seconds", 0.05), Map.of())));
        sched.start();
        try {
            long deadline = System.currentTimeMillis() + 3000;
            @SuppressWarnings("unchecked")
            Map<String, Object> state = null;
            while (System.currentTimeMillis() < deadline) {
                state = (Map<String, Object>)
                        ((Map<String, Object>) sched.status().get("jobs")).get("f1");
                if (((Number) state.get("consecutive_failures")).intValue() >= 1) {
                    break;
                }
                Thread.sleep(20);
            }
            assertNotNull(state);
            assertEquals("error", state.get("last_outcome"));
            assertTrue(((Number) state.get("consecutive_failures")).intValue() >= 1);
            assertTrue(String.valueOf(state.get("last_error")).contains("boom"));
            assertEquals("degraded", sched.health());
        } finally {
            sched.stop();
        }
    }

    @Test
    void triggerKnownAndUnknownJobs() throws Exception {
        String type = uniqueType("trigger");
        AtomicInteger calls = new AtomicInteger();
        JobRunners.register(type, (rt, params) -> {
            calls.incrementAndGet();
            return "ok";
        });
        Scheduler sched = new Scheduler(runtime(), List.of(new SchedulerJob(
                "c1", type, Map.of("every_seconds", 3600), Map.of())));
        try {
            assertFalse(sched.trigger("nope"));
            assertTrue(sched.trigger("c1"));
            long deadline = System.currentTimeMillis() + 3000;
            while (calls.get() < 1 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertTrue(calls.get() >= 1);
        } finally {
            sched.stop();
        }
    }

    @Test
    void triggerIsMutexPerJob() throws Exception {
        String type = uniqueType("mutex");
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        JobRunners.register(type, (rt, params) -> {
            calls.incrementAndGet();
            started.countDown();
            release.await(5, TimeUnit.SECONDS);
            return "ok";
        });
        Scheduler sched = new Scheduler(runtime(), List.of(new SchedulerJob(
                "mutex1", type, Map.of("every_seconds", 3600), Map.of())));
        try {
            assertTrue(sched.trigger("mutex1"));
            assertTrue(started.await(3, TimeUnit.SECONDS));
            assertTrue(sched.trigger("mutex1"));
            Thread.sleep(150);
            assertEquals(1, calls.get(), "同一任务重入触发必须互斥");
        } finally {
            release.countDown();
            sched.stop();
        }
    }

    @Test
    void statusAndHealthBeforeStart() throws Exception {
        Scheduler sched = new Scheduler(runtime(), List.of(new SchedulerJob(
                "t", "noop", Map.of("every_seconds", 3600), Map.of())));
        Map<String, Object> status = sched.status();
        assertEquals(false, status.get("running"));
        @SuppressWarnings("unchecked")
        Map<String, Object> job = (Map<String, Object>)
                ((Map<String, Object>) status.get("jobs")).get("t");
        assertEquals("noop", job.get("type"));
        assertEquals("pending", job.get("last_outcome"));
        assertNull(job.get("last_run_at"));
        assertEquals(0, job.get("consecutive_failures"));
        assertEquals("", job.get("last_error"));
        assertEquals("degraded", sched.health(), "未运行的调度器健康口径为 degraded");
        sched.start();
        try {
            assertEquals("ok", sched.health());
        } finally {
            sched.stop();
        }
        assertEquals("degraded", sched.health());
    }

    @Test
    void holderNullSchedulerIsSafe() {
        SchedulerHolder holder = new SchedulerHolder(null);
        assertNull(holder.scheduler());
        holder.stop();
    }
}
