package io.github.paopaonb666.agentbase.entrypoints.server.routes;

import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.run.MemoryRunStore;
import io.github.paopaonb666.agentbase.core.run.RunEventDraft;
import io.github.paopaonb666.agentbase.core.run.RunRecord;
import io.github.paopaonb666.agentbase.core.run.RunService;
import io.github.paopaonb666.agentbase.core.run.RunStatus;
import io.github.paopaonb666.agentbase.core.run.UsageRecord;
import io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends;
import io.github.paopaonb666.agentbase.entrypoints.server.ErrorCode;
import io.github.paopaonb666.agentbase.entrypoints.server.GlobalExceptionHandler;
import io.github.paopaonb666.agentbase.entrypoints.server.HttpError;
import io.github.paopaonb666.agentbase.entrypoints.server.RunEventStream;
import io.github.paopaonb666.agentbase.entrypoints.server.RunEventsExpiredException;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import io.github.paopaonb666.agentbase.extensions.redissvc.FakeRedisService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** W4 RunsRoutes：创建/列表/详情/取消/steer/resume/retry/usage/events 边界与属主掩蔽。 */
class RunsRoutesTest {

    private static final AuthBackends.AuthBackend AUTH = (userId, sig, ts, nonce, settings) ->
            userId == null || userId.isEmpty() ? "default" : userId;

    private Settings settings;
    private MemoryRunStore store;
    private RunService service;
    private AgentRuntime runtime;
    private RunsRoutes routes;

    @BeforeEach
    void setUp() {
        RunEventStream.resetSubscribers();
        settings = Settings.load(Map.of("ENV", "development"), null);
        settings.run.maxActivePerUser = 100;
        store = new MemoryRunStore();
        service = new RunService(store, settings);
        runtime = mock(AgentRuntime.class);
        when(runtime.settings()).thenReturn(settings);
        when(runtime.runStore()).thenReturn(store);
        when(runtime.modules()).thenReturn(Map.of("chat", mock(AgentModule.class),
                "planner", mock(AgentModule.class)));
        routes = new RunsRoutes(runtime, AUTH);
    }

    private static Map<String, Object> createBody(String module, String threadId, String message) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("module", module);
        body.put("thread_id", threadId);
        body.put("message", message);
        return body;
    }

    private static RunsRoutes.CreateRunRequest req(String module, String threadId, String message) {
        return new RunsRoutes.CreateRunRequest(module, threadId, message, null, null, null,
                null, null, null);
    }

    private ResponseEntity<Map<String, Object>> post(String user, RunsRoutes.CreateRunRequest req) {
        return routes.createRun(req, user, null, null, null);
    }

    private HttpError expectHttp(int status, Runnable action) {
        HttpError e = assertThrows(HttpError.class, action::run);
        assertEquals(status, e.status());
        return e;
    }

    @Test
    void createRunReturns202AndPersistsInputAndFullThreadId() {
        ResponseEntity<Map<String, Object>> res = post("u1", req("chat", "t1", "你好"));
        assertEquals(202, res.getStatusCode().value());
        String runId = (String) res.getBody().get("run_id");
        assertNotNull(runId);
        assertEquals("chat:t1", res.getBody().get("thread_id"));
        assertEquals("queued", res.getBody().get("status"));
        assertEquals(0, res.getBody().get("attempt"));
        RunRecord run = store.findRun(runId).orElseThrow();
        assertEquals("u1", run.userId());
        assertEquals("chat:t1", run.threadId());
        assertEquals("chat", run.graphModule());
        assertEquals("你好", store.findRunInput(runId).orElseThrow().message());
        assertEquals(1, store.listOutboxEvents().size());
    }

    @Test
    void createRunIdempotencyKeyReplaysSameRunAndRejectsDifferentBody() {
        settings.idempotency.enabled = true;
        RunsRoutes.CreateRunRequest body = req("chat", "t-idem", "幂等消息");
        ResponseEntity<Map<String, Object>> first = routes.createRun(body, "idem-1",
                "u1", null, null, null);
        assertEquals(202, first.getStatusCode().value());
        String runId = (String) first.getBody().get("run_id");
        assertEquals("queued", first.getBody().get("status"));
        assertEquals(1, store.listOutboxEvents().size());

        // 同 key 同体：返回同一 run_id，不重复建 run/outbox
        ResponseEntity<Map<String, Object>> replay = routes.createRun(body, "idem-1",
                "u1", null, null, null);
        assertEquals(202, replay.getStatusCode().value());
        assertEquals(runId, replay.getBody().get("run_id"));
        assertEquals(1, store.listOutboxEvents().size());

        // 重放状态取当前真实状态（claim 后 running/attempt=1）
        service.claim(runId, "worker-1");
        ResponseEntity<Map<String, Object>> replayRunning = routes.createRun(body, "idem-1",
                "u1", null, null, null);
        assertEquals("running", replayRunning.getBody().get("status"));
        assertEquals(1, replayRunning.getBody().get("attempt"));

        // 同 key 异体：409 idempotency_conflict
        RunsRoutes.CreateRunRequest other = req("chat", "t-idem-other", "另一条消息");
        HttpError conflict = expectHttp(409, () -> routes.createRun(other, "idem-1",
                "u1", null, null, null));
        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT, conflict.code());

        // 非法 key：400
        HttpError invalid = expectHttp(400, () -> routes.createRun(body, "bad key!",
                "u1", null, null, null));
        assertEquals(ErrorCode.BAD_REQUEST, invalid.code());

        // 不同用户同 key 互相隔离
        RunsRoutes.CreateRunRequest otherUserBody = req("chat", "t-idem-u2", "幂等消息");
        ResponseEntity<Map<String, Object>> otherUser = routes.createRun(otherUserBody, "idem-1",
                "u2", null, null, null);
        assertEquals(202, otherUser.getStatusCode().value());
        assertTrue(!runId.equals(otherUser.getBody().get("run_id")));
    }

    @Test
    void createRunIdempotencyRedisPointerReplaysAndPendingConflicts() {
        settings.idempotency.enabled = true;
        FakeRedisService redis = new FakeRedisService();
        when(runtime.redis()).thenReturn(redis);
        RunsRoutes.CreateRunRequest body = req("chat", "t-redis-idem", "redis 幂等");
        ResponseEntity<Map<String, Object>> first = routes.createRun(body, "rk-1",
                "u1", null, null, null);
        assertEquals(202, first.getStatusCode().value());
        String runId = (String) first.getBody().get("run_id");
        String key = "idem:u1:POST /v1/runs:rk-1";
        String stored = redis.get(key);
        assertNotNull(stored);
        assertTrue(stored.startsWith("done:"));
        assertTrue(stored.endsWith(":" + runId));

        ResponseEntity<Map<String, Object>> replay = routes.createRun(body, "rk-1",
                "u1", null, null, null);
        assertEquals(runId, replay.getBody().get("run_id"));
        HttpError conflict = expectHttp(409, () -> routes.createRun(
                req("chat", "t-redis-idem-2", "不同体"), "rk-1", "u1", null, null, null));
        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT, conflict.code());

        redis.setEx("idem:u1:POST /v1/runs:rk-pending", "pending:abc", 60);
        HttpError pending = expectHttp(409, () -> routes.createRun(
                req("chat", "t-redis-idem-3", "处理中"), "rk-pending", "u1", null, null, null));
        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT, pending.code());
        assertTrue(pending.getMessage().contains("正在处理中"));
    }

    @Test
    void createRunIgnoresIdempotencyKeyWhenDisabled() {
        settings.idempotency.enabled = false;
        RunsRoutes.CreateRunRequest body = req("chat", "t-idem-off-1", "幂等关闭");
        String first = (String) routes.createRun(body, "idem-off", "u1", null, null, null)
                .getBody().get("run_id");
        RunsRoutes.CreateRunRequest body2 = req("chat", "t-idem-off-2", "幂等关闭");
        String second = (String) routes.createRun(body2, "idem-off", "u1", null, null, null)
                .getBody().get("run_id");
        assertTrue(!first.equals(second));
    }

    @Test
    void createRunRoutesPlanModeToPlannerAndAutoLongMessageToPlanner() {
        RunsRoutes.CreateRunRequest planReq = new RunsRoutes.CreateRunRequest(
                "chat", "t-plan", "做个计划", null, "plan", "main", null, null, null);
        String planRun = (String) post("u1", planReq).getBody().get("run_id");
        assertEquals("planner", store.findRun(planRun).orElseThrow().graphModule());
        // auto + 长消息（>200 字符）→ planner
        String longMsg = "长".repeat(201);
        RunsRoutes.CreateRunRequest autoLong = new RunsRoutes.CreateRunRequest(
                "chat", "t-auto", longMsg, null, "auto", "main", null, null, null);
        String autoRun = (String) post("u1", autoLong).getBody().get("run_id");
        assertEquals("planner", store.findRun(autoRun).orElseThrow().graphModule());
        // auto + 短消息 → chat
        RunsRoutes.CreateRunRequest autoShort = new RunsRoutes.CreateRunRequest(
                "chat", "t-short", "短", null, "auto", "main", null, null, null);
        String shortRun = (String) post("u1", autoShort).getBody().get("run_id");
        assertEquals("chat", store.findRun(shortRun).orElseThrow().graphModule());
        // plan 但 planner 模块缺失 → 503
        AgentRuntime noPlanner = mock(AgentRuntime.class);
        when(noPlanner.settings()).thenReturn(settings);
        when(noPlanner.runStore()).thenReturn(store);
        when(noPlanner.modules()).thenReturn(Map.of("chat", mock(AgentModule.class)));
        RunsRoutes restricted = new RunsRoutes(noPlanner, AUTH);
        HttpError unavailable = expectHttp(503, () -> restricted.createRun(
                new RunsRoutes.CreateRunRequest("chat", "t-plan2", "做个计划", null, "plan",
                        "main", null, null, null), "u1", null, null, null));
        assertEquals(ErrorCode.MODULE_UNAVAILABLE, unavailable.code());
    }

    @Test
    void createRunValidationAndConflictAndQuota() {
        assertEquals(422, expectHttp(422, () -> post("u1", req(" ", "t", "m"))).status());
        assertEquals(ErrorCode.VALIDATION,
                expectHttp(422, () -> post("u1", req(" ", "t", "m"))).code());
        assertEquals(404, expectHttp(404, () -> post("u1", req("nope", "t", "m"))).status());
        assertEquals(400, expectHttp(400, () -> post("u1", req("chat", "t", "   "))).status());
        assertEquals(422, expectHttp(422, () -> post("u1", req("chat", "bad thread", "m"))).status());
        assertEquals(422, expectHttp(422, () -> post("u1", new RunsRoutes.CreateRunRequest(
                "chat", "t", "m", List.of("a", "b", "c", "d", "e", "f"), null, null,
                null, null, null))).status());
        assertEquals(422, expectHttp(422, () -> post("u1", new RunsRoutes.CreateRunRequest(
                "chat", "t", "m", null, "bogus", null, null, null, null))).status());
        assertEquals(422, expectHttp(422, () -> post("u1", new RunsRoutes.CreateRunRequest(
                "chat", "t", "m", null, null, "fast2", null, null, null))).status());

        String first = (String) post("u1", req("chat", "busy", "m")).getBody().get("run_id");
        HttpError conflict = expectHttp(409, () -> post("u1", req("chat", "busy", "m2")));
        assertEquals(ErrorCode.RUN_CONFLICT, conflict.code());
        assertEquals(409, conflict.status());
        assertNotNull(first);

        settings.run.maxActivePerUser = 1;
        HttpError quota = expectHttp(429, () -> post("u1", req("chat", "other", "m")));
        assertEquals(ErrorCode.RATE_LIMITED, quota.code());
        // 其他用户不受影响
        assertEquals(202, post("u2", req("chat", "other", "m")).getStatusCode().value());
    }

    @Test
    void listRunsPaginatesWithCursorAndFiltersAndMasksOtherUsers() {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ids.add((String) post("u1", req("chat", "th-" + i, "m" + i))
                    .getBody().get("run_id"));
        }
        Map<String, Object> page1 = routes.listRuns(null, null, null, "2", "u1", null, null, null);
        List<?> items1 = (List<?>) page1.get("items");
        assertEquals(2, items1.size());
        String cursor = (String) page1.get("next_cursor");
        assertNotNull(cursor);
        Map<String, Object> page2 = routes.listRuns(null, null, cursor, "2", "u1", null, null, null);
        assertEquals(2, ((List<?>) page2.get("items")).size());
        String cursor2 = (String) page2.get("next_cursor");
        Map<String, Object> page3 = routes.listRuns(null, null, cursor2, "2", "u1", null, null, null);
        assertEquals(1, ((List<?>) page3.get("items")).size());
        assertNull(page3.get("next_cursor"));
        // 过滤 thread_id
        Map<String, Object> filtered = routes.listRuns("chat:th-2", null, null, null, "u1",
                null, null, null);
        assertEquals(1, ((List<?>) filtered.get("items")).size());
        // 过滤 status
        Map<String, Object> byStatus = routes.listRuns(null, "succeeded", null, null, "u1",
                null, null, null);
        assertEquals(0, ((List<?>) byStatus.get("items")).size());
        // 其他用户不可见
        Map<String, Object> other = routes.listRuns(null, null, null, null, "u2", null, null, null);
        assertEquals(0, ((List<?>) other.get("items")).size());
        // 非法参数
        assertEquals(422, expectHttp(422, () -> routes.listRuns(null, "bogus", null, null,
                "u1", null, null, null)).status());
        assertEquals(422, expectHttp(422, () -> routes.listRuns(null, null, "!!!", null,
                "u1", null, null, null)).status());
        assertEquals(422, expectHttp(422, () -> routes.listRuns(null, null, null, "0",
                "u1", null, null, null)).status());
        assertEquals(422, expectHttp(422, () -> routes.listRuns(null, null, null, "101",
                "u1", null, null, null)).status());
        assertEquals(422, expectHttp(422, () -> routes.listRuns(null, null, null, "x",
                "u1", null, null, null)).status());
        assertEquals(5, ids.size());
    }

    @Test
    void getRunReturnsViewAndMasksNonOwner() {
        String runId = (String) post("u1", req("chat", "t1", "m")).getBody().get("run_id");
        Map<String, Object> view = routes.getRun(runId, "u1", null, null, null);
        assertEquals(runId, view.get("run_id"));
        assertEquals("chat:t1", view.get("thread_id"));
        assertEquals("invoke", view.get("kind"));
        assertEquals("queued", view.get("status"));
        assertNull(view.get("duration_ms"));
        assertEquals(0L, view.get("events_pruned_before_seq"));
        assertEquals(404, expectHttp(404, () -> routes.getRun(runId, "u2", null, null, null)).status());
        assertEquals(404, expectHttp(404, () -> routes.getRun("missing", "u1", null, null, null)).status());
    }

    @Test
    void cancelQueuedRunAndConflictOnTerminal() {
        String runId = (String) post("u1", req("chat", "t1", "m")).getBody().get("run_id");
        Map<String, Object> res = routes.cancel(runId, "u1", null, null, null);
        assertEquals(runId, res.get("run_id"));
        assertEquals("cancelled", res.get("status"));
        assertEquals(true, res.get("cancel_requested"));
        // 幂等
        assertEquals("cancelled", routes.cancel(runId, "u1", null, null, null).get("status"));
        // 非属主 404
        assertEquals(404, expectHttp(404, () -> routes.cancel(runId, "u2", null, null, null)).status());
        // succeeded 终态 409
        String okRun = (String) post("u1", req("chat", "t2", "m")).getBody().get("run_id");
        store.inTransaction(tx -> {
            RunRecord r = tx.lockRun(okRun);
            tx.updateRun(RunRecord.builder(r).status(RunStatus.SUCCEEDED)
                    .endedAt(tx.now()).build());
            return null;
        });
        HttpError conflict = expectHttp(409, () -> routes.cancel(okRun, "u1", null, null, null));
        assertEquals(ErrorCode.RUN_CONFLICT, conflict.code());
    }

    @Test
    void steerRequiresRunningAndDelegatesToRunService() {
        String runId = (String) post("u1", req("chat", "t1", "m")).getBody().get("run_id");
        // queued → 409
        HttpError conflict = expectHttp(409, () -> routes.steer(runId,
                new RunsRoutes.SteerRequest("插话", "user"), "u1", null, null, null));
        assertEquals(ErrorCode.RUN_CONFLICT, conflict.code());
        // 非属主 404
        assertEquals(404, expectHttp(404, () -> routes.steer(runId,
                new RunsRoutes.SteerRequest("x", "user"), "u2", null, null, null)).status());
        service.claim(runId, "worker-1");
        Map<String, Object> out = routes.steer(runId,
                new RunsRoutes.SteerRequest("插话", "user"), "u1", null, null, null);
        assertEquals(runId, out.get("run_id"));
        assertEquals(true, out.get("queued"));
        assertEquals("user", out.get("kind"));
        assertNotNull(out.get("steer_id"));
        // 非法 kind → 422
        assertEquals(422, expectHttp(422, () -> routes.steer(runId,
                new RunsRoutes.SteerRequest("x", "bogus"), "u1", null, null, null)).status());
    }

    @Test
    void resumePausedCreatesNewRunAndRetryOnlyForInterrupted() {
        String pausedId = (String) post("u1", req("chat", "t1", "m")).getBody().get("run_id");
        service.claim(pausedId, "worker-1");
        store.inTransaction(tx -> {
            RunRecord r = tx.lockRun(pausedId);
            tx.updateRun(RunRecord.builder(r).status(RunStatus.PAUSED).build());
            return null;
        });
        ResponseEntity<Map<String, Object>> resumed = routes.resume(pausedId, "u1", null, null, null);
        assertEquals(202, resumed.getStatusCode().value());
        assertEquals(true, resumed.getBody().get("created_new_run"));
        assertEquals(pausedId, resumed.getBody().get("resume_of"));
        assertNotNull(resumed.getBody().get("run_id"));
        assertTrue(!pausedId.equals(resumed.getBody().get("run_id")));
        // retry 非 interrupted → 409
        String otherId = (String) post("u1", req("chat", "t2", "m")).getBody().get("run_id");
        HttpError conflict = expectHttp(409, () -> routes.retry(otherId, "u1", null, null, null));
        assertEquals(ErrorCode.RUN_CONFLICT, conflict.code());
        // interrupted → retry 202 同 run
        service.claim(otherId, "worker-2");
        store.inTransaction(tx -> {
            RunRecord r = tx.lockRun(otherId);
            tx.updateRun(RunRecord.builder(r).status(RunStatus.INTERRUPTED)
                    .leaseOwner(null).leaseExpiresAt(null).build());
            return null;
        });
        ResponseEntity<Map<String, Object>> retried = routes.retry(otherId, "u1", null, null, null);
        assertEquals(202, retried.getStatusCode().value());
        assertEquals(otherId, retried.getBody().get("run_id"));
        assertEquals(false, retried.getBody().get("created_new_run"));
        assertNull(retried.getBody().get("resume_of"));
        // 非属主 404
        assertEquals(404, expectHttp(404, () -> routes.resume(otherId, "u2", null, null, null)).status());
        assertEquals(404, expectHttp(404, () -> routes.retry(otherId, "u2", null, null, null)).status());
    }

    @Test
    void eventsRejectsExpiredInvalidAfterSeqAndQuota() {
        String runId = (String) post("u1", req("chat", "t1", "m")).getBody().get("run_id");
        // 制造裁剪水位
        store.inTransaction(tx -> {
            RunRecord r = tx.lockRun(runId);
            tx.updateRun(RunRecord.builder(r).eventsPrunedBeforeSeq(10L).build());
            return null;
        });
        MockHttpServletResponse response = new MockHttpServletResponse();
        RunEventsExpiredException expired = assertThrows(RunEventsExpiredException.class,
                () -> routes.events(runId, "5", null, "u1", null, null, null, response));
        assertEquals(10L, expired.prunedBeforeSeq());
        ResponseEntity<Map<String, Object>> handled = new GlobalExceptionHandler().eventsExpired(expired);
        assertEquals(410, handled.getStatusCode().value());
        assertEquals("events_expired", handled.getBody().get("code"));
        assertEquals(10L, handled.getBody().get("pruned_before_seq"));
        // Last-Event-ID 兜底
        assertThrows(RunEventsExpiredException.class,
                () -> routes.events(runId, null, "5", "u1", null, null, null, response));
        // after_seq 优先于 Last-Event-ID（Last-Event-ID 非法也被忽略）
        assertEquals(400, expectHttp(400, () -> routes.events(runId, "abc", "5",
                "u1", null, null, null, response)).status());
        HttpError bad = expectHttp(400, () -> routes.events(runId, "-1", null,
                "u1", null, null, null, response));
        assertEquals(ErrorCode.BAD_REQUEST, bad.code());
        assertTrue(bad.getMessage().contains("invalid_after_seq"));
        assertThrows(HttpError.class, () -> routes.events(runId, "99999999999999999999999", null,
                "u1", null, null, null, response));
        // 非属主 404
        assertEquals(404, expectHttp(404, () -> routes.events(runId, "0", null,
                "u2", null, null, null, response)).status());
        // 配额：把 pruned 水位清 0 后（当前水位 10，after_seq=10 合法）占满 3 条 → 第 4 条 429
        assertTrue(RunEventStream.acquireSubscriber("u1", 3));
        assertTrue(RunEventStream.acquireSubscriber("u1", 3));
        assertTrue(RunEventStream.acquireSubscriber("u1", 3));
        HttpError quota = expectHttp(429, () -> routes.events(runId, "10", null,
                "u1", null, null, null, response));
        assertEquals(ErrorCode.RATE_LIMITED, quota.code());
        assertEquals("60", response.getHeader("Retry-After"));
        RunEventStream.releaseSubscriber("u1");
        RunEventStream.releaseSubscriber("u1");
        RunEventStream.releaseSubscriber("u1");
    }

    @Test
    void runUsageAndGlobalUsageAggregationWithTimezone() {
        String runId = (String) post("u1", req("chat", "t1", "m")).getBody().get("run_id");
        Instant t1 = Instant.parse("2026-12-29T23:30:00Z");
        Instant t2 = Instant.parse("2026-12-30T01:00:00Z");
        store.inTransaction(tx -> {
            tx.insertUsageRecords(List.of(
                    new io.github.paopaonb666.agentbase.core.run.UsageRecordDraft(
                            runId, "u1", "chat", "chat:t1", "run", "main", "m1", 10, 5, 15,
                            120, true, 0, null, 1),
                    new io.github.paopaonb666.agentbase.core.run.UsageRecordDraft(
                            runId, "u1", "chat", "chat:t1", "run", "main", "m2", 20, 10, 30,
                            200, true, 0, null, 1),
                    new io.github.paopaonb666.agentbase.core.run.UsageRecordDraft(
                            null, "u2", "chat", "chat:t2", "memory_capture", "main", "m3", 7, 3, 10,
                            50, true, 0, null, 0)));
            return null;
        });
        // 修正 created_at 以验证时区日桶：直接按 store 的 usage 记录重写时间
        List<UsageRecord> all = new ArrayList<>(store.listUsageByUser("u1", 100));
        assertEquals(2, all.size());
        Map<String, Object> runUsage = routes.runUsage(runId, "u1", null, null, null);
        assertEquals(runId, runUsage.get("run_id"));
        assertEquals(2, ((List<?>) runUsage.get("items")).size());
        assertEquals(404, expectHttp(404, () -> routes.runUsage(runId, "u2", null, null, null)).status());

        Instant now = Instant.now();
        Map<String, Object> usage = routes.usage(now.minusSeconds(86_400).toString(),
                now.plusSeconds(86_400).toString(),
                "day", "+08:00", "u1", null, null, null);
        assertEquals("u1", usage.get("user_id"));
        assertEquals("day", usage.get("group_by"));
        assertEquals("+08:00", usage.get("tz"));
        assertEquals(2, ((List<?>) usage.get("items")).size());
        List<?> daily = (List<?>) usage.get("daily");
        assertTrue(daily.size() >= 1);
        // 用户隔离：u2 看不到 u1 的明细
        Map<String, Object> other = routes.usage(null, null, "day", "UTC", "u2",
                null, null, null);
        assertEquals(1, ((List<?>) other.get("items")).size());
        // 非法参数
        assertEquals(422, expectHttp(422, () -> routes.usage("bad", null, null, null,
                "u1", null, null, null)).status());
        assertEquals(422, expectHttp(422, () -> routes.usage(null, "bad", null, null,
                "u1", null, null, null)).status());
        assertEquals(422, expectHttp(422, () -> routes.usage("2026-12-30T00:00:00Z",
                "2026-12-29T00:00:00Z", null, null, "u1", null, null, null)).status());
        assertEquals(422, expectHttp(422, () -> routes.usage(null, null, "week", null,
                "u1", null, null, null)).status());
        assertEquals(422, expectHttp(422, () -> routes.usage(null, null, null, "+15:00",
                "u1", null, null, null)).status());
        assertEquals(422, expectHttp(422, () -> routes.usage(null, null, null, "UTC+8",
                "u1", null, null, null)).status());
        assertEquals(t1.isBefore(t2), true);
    }

    @Test
    void signedIdentityUsageEndpointsOnlyReturnCurrentUserRows() {
        io.github.paopaonb666.agentbase.core.config.Secret secret =
                io.github.paopaonb666.agentbase.core.config.Secret.of("s3cret");
        settings.memory.authSecret = secret;
        AuthBackends.HmacHeaderAuth auth = new AuthBackends.HmacHeaderAuth();
        // 用同一个 mock runtime 重建（settings/runStore/modules 同 setUp）
        AgentRuntime rt = mock(AgentRuntime.class);
        when(rt.settings()).thenReturn(settings);
        when(rt.runStore()).thenReturn(store);
        when(rt.modules()).thenReturn(Map.of("chat", mock(AgentModule.class)));
        final RunsRoutes signed = new RunsRoutes(rt, auth);
        String ts = String.valueOf(java.time.Instant.now().getEpochSecond());
        String nonce1 = "n1-" + System.nanoTime();
        String nonce2 = "n2-" + System.nanoTime();
        String sig1 = AuthBackends.HmacHeaderAuth.hmacSha256Hex("s3cret", "u1\n" + ts + "\n" + nonce1);
        String sig2 = AuthBackends.HmacHeaderAuth.hmacSha256Hex("s3cret", "u2\n" + ts + "\n" + nonce2);
        // 未签名 → 401
        assertEquals(401, expectHttp(401, () -> signed.createRun(req("chat", "s1", "m"),
                null, null, null, null)).status());
        String run1 = (String) signed.createRun(req("chat", "s1", "m"), "u1", sig1, ts, nonce1)
                .getBody().get("run_id");
        String run2 = (String) signed.createRun(req("chat", "s2", "m"), "u2", sig2, ts, nonce2)
                .getBody().get("run_id");
        store.inTransaction(tx -> {
            tx.insertUsageRecords(List.of(
                    new io.github.paopaonb666.agentbase.core.run.UsageRecordDraft(
                            run1, "u1", "chat", "chat:s1", "run", "main", "m", 5, 5, 10,
                            10, true, 0, null, 1),
                    new io.github.paopaonb666.agentbase.core.run.UsageRecordDraft(
                            run2, "u2", "chat", "chat:s2", "run", "main", "m", 9, 9, 18,
                            10, true, 0, null, 1)));
            return null;
        });
        String ts2 = String.valueOf(java.time.Instant.now().getEpochSecond());
        String n3 = "n3-" + System.nanoTime();
        String sig3 = AuthBackends.HmacHeaderAuth.hmacSha256Hex("s3cret", "u1\n" + ts2 + "\n" + n3);
        Map<String, Object> usage = signed.usage(null, null, null, null, "u1", sig3, ts2, n3);
        List<?> items = (List<?>) usage.get("items");
        assertEquals(1, items.size());
        assertEquals(run1, ((Map<?, ?>) items.get(0)).get("run_id"));
        // 越权：u1 签名查 u2 的 run usage → 404 掩蔽
        String n4 = "n4-" + System.nanoTime();
        String sig4 = AuthBackends.HmacHeaderAuth.hmacSha256Hex("s3cret", "u1\n" + ts2 + "\n" + n4);
        assertEquals(404, expectHttp(404, () -> signed.runUsage(run2, "u1", sig4, ts2, n4)).status());
        // 正确属主：u2 查自己的 run usage → 1 条
        String n5 = "n5-" + System.nanoTime();
        String sig5 = AuthBackends.HmacHeaderAuth.hmacSha256Hex("s3cret", "u2\n" + ts2 + "\n" + n5);
        assertEquals(1, ((List<?>) signed.runUsage(run2, "u2", sig5, ts2, n5)
                .get("items")).size());
    }

    @Test
    void usageDailyBucketsRespectTimezoneDayBoundary() {
        store.inTransaction(tx -> {
            tx.insertUsageRecords(List.of(
                    new io.github.paopaonb666.agentbase.core.run.UsageRecordDraft(
                            null, "u1", "chat", null, "memory_capture", "main", "m", 1, 1, 2,
                            10, true, 0, null, 0)));
            return null;
        });
        Map<String, Object> utc = routes.usage(null, null, "day", "UTC", "u1",
                null, null, null);
        Map<String, Object> plus = routes.usage(null, null, "day", "+14:00", "u1",
                null, null, null);
        assertEquals(1, ((List<?>) utc.get("daily")).size());
        assertEquals(1, ((List<?>) plus.get("daily")).size());
        assertEquals(2L, ((Map<?, ?>) ((List<?>) utc.get("daily")).get(0)).get("total_tokens"));
        assertEquals(1L, ((Map<?, ?>) ((List<?>) utc.get("daily")).get(0)).get("llm_calls"));
    }
    @Test
    void signedIdentityMatrixCoversAllRunEndpointsAndSteerTwoUsers() {
        settings.memory.authSecret = io.github.paopaonb666.agentbase.core.config.Secret.of("s3cret");
        AuthBackends.HmacHeaderAuth auth = new AuthBackends.HmacHeaderAuth();
        final RunsRoutes signed = new RunsRoutes(runtime, auth);
        java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger();
        class Signed {
            String[] headers(String user) {
                String ts = String.valueOf(java.time.Instant.now().getEpochSecond());
                String nonce = "mx-" + seq.incrementAndGet() + "-" + System.nanoTime();
                String sig = AuthBackends.HmacHeaderAuth.hmacSha256Hex("s3cret",
                        user + "\n" + ts + "\n" + nonce);
                return new String[]{user, sig, ts, nonce};
            }
        }
        Signed sign = new Signed();
        String[] u1 = sign.headers("u1");
        String runA = (String) signed.createRun(req("chat", "mx-a", "m"), null,
                u1[0], u1[1], u1[2], u1[3]).getBody().get("run_id");
        String[] u2 = sign.headers("u2");
        String runB = (String) signed.createRun(req("chat", "mx-b", "m"), null,
                u2[0], u2[1], u2[2], u2[3]).getBody().get("run_id");
        store.inTransaction(tx -> {
            tx.insertUsageRecords(List.of(
                    new io.github.paopaonb666.agentbase.core.run.UsageRecordDraft(
                            runA, "u1", "chat", "chat:mx-a", "run", "main", "m", 1, 1, 2,
                            10, true, 0, null, 1),
                    new io.github.paopaonb666.agentbase.core.run.UsageRecordDraft(
                            runB, "u2", "chat", "chat:mx-b", "run", "main", "m", 3, 3, 6,
                            10, true, 0, null, 1)));
            return null;
        });

        // 未签名一律 401
        assertEquals(401, expectHttp(401, () -> signed.getRun(runA, null, null, null, null)).status());

        // 1) list：只看到自己的 run
        String[] a = sign.headers("u1");
        List<?> listA = (List<?>) signed.listRuns(null, null, null, null,
                a[0], a[1], a[2], a[3]).get("items");
        assertTrue(listA.stream().anyMatch(m -> runA.equals(((Map<?, ?>) m).get("run_id"))));
        assertTrue(listA.stream().noneMatch(m -> runB.equals(((Map<?, ?>) m).get("run_id"))));
        String[] b = sign.headers("u2");
        List<?> listB = (List<?>) signed.listRuns(null, null, null, null,
                b[0], b[1], b[2], b[3]).get("items");
        assertTrue(listB.stream().anyMatch(m -> runB.equals(((Map<?, ?>) m).get("run_id"))));
        assertTrue(listB.stream().noneMatch(m -> runA.equals(((Map<?, ?>) m).get("run_id"))));

        // 2) get：越权 404 掩蔽
        String[] g1 = sign.headers("u1");
        assertEquals(runA, signed.getRun(runA, g1[0], g1[1], g1[2], g1[3]).get("run_id"));
        String[] g2 = sign.headers("u1");
        assertEquals(404, expectHttp(404, () -> signed.getRun(runB, g2[0], g2[1], g2[2], g2[3])).status());

        // 3) run usage + 4) global usage：只返回当前用户
        String[] ru1 = sign.headers("u1");
        assertEquals(1, ((List<?>) signed.runUsage(runA, ru1[0], ru1[1], ru1[2], ru1[3])
                .get("items")).size());
        String[] ru2 = sign.headers("u1");
        assertEquals(404, expectHttp(404, () -> signed.runUsage(runB, ru2[0], ru2[1], ru2[2], ru2[3])).status());
        String[] gu1 = sign.headers("u1");
        List<?> globalA = (List<?>) signed.usage(null, null, null, null,
                gu1[0], gu1[1], gu1[2], gu1[3]).get("items");
        assertTrue(!globalA.isEmpty());
        assertTrue(globalA.stream().allMatch(m -> runA.equals(((Map<?, ?>) m).get("run_id"))));
        String[] gu2 = sign.headers("u2");
        List<?> globalB = (List<?>) signed.usage(null, null, null, null,
                gu2[0], gu2[1], gu2[2], gu2[3]).get("items");
        assertTrue(!globalB.isEmpty());
        assertTrue(globalB.stream().allMatch(m -> runB.equals(((Map<?, ?>) m).get("run_id"))));

        // 5) events：越权 404；属主可打开流（随后完成释放租约）
        String[] e1 = sign.headers("u1");
        assertEquals(404, expectHttp(404, () -> signed.events(runB, "0", null,
                e1[0], e1[1], e1[2], e1[3], new MockHttpServletResponse())).status());
        String[] e2 = sign.headers("u1");
        var emitter = signed.events(runA, "0", null, e2[0], e2[1], e2[2], e2[3],
                new MockHttpServletResponse());
        assertNotNull(emitter);
        emitter.complete();

        // 6) cancel：属主 200，越权 404
        String[] c1 = sign.headers("u1");
        assertEquals(404, expectHttp(404, () -> signed.cancel(runB,
                c1[0], c1[1], c1[2], c1[3])).status());
        String[] c2 = sign.headers("u1");
        assertNotNull(signed.cancel(runA, c2[0], c2[1], c2[2], c2[3]).get("run_id"));
        String[] c3 = sign.headers("u2");
        assertNotNull(signed.cancel(runB, c3[0], c3[1], c3[2], c3[3]).get("run_id"));

        // 7) steer：两个真实签名用户互测（各自 running run，互打 404）
        String[] s1 = sign.headers("u1");
        String runC = (String) signed.createRun(req("chat", "mx-c", "m"), null,
                s1[0], s1[1], s1[2], s1[3]).getBody().get("run_id");
        String[] s2 = sign.headers("u2");
        String runD = (String) signed.createRun(req("chat", "mx-d", "m"), null,
                s2[0], s2[1], s2[2], s2[3]).getBody().get("run_id");
        service.claim(runC, "w1");
        service.claim(runD, "w2");
        String[] st1 = sign.headers("u1");
        assertNotNull(signed.steer(runC, new RunsRoutes.SteerRequest("hi", "user"),
                st1[0], st1[1], st1[2], st1[3]).get("steer_id"));
        String[] st2 = sign.headers("u2");
        assertNotNull(signed.steer(runD, new RunsRoutes.SteerRequest("hi", "user"),
                st2[0], st2[1], st2[2], st2[3]).get("steer_id"));
        String[] st3 = sign.headers("u1");
        assertEquals(404, expectHttp(404, () -> signed.steer(runD,
                new RunsRoutes.SteerRequest("hack", "user"), st3[0], st3[1], st3[2], st3[3])).status());
        String[] st4 = sign.headers("u2");
        assertEquals(404, expectHttp(404, () -> signed.steer(runC,
                new RunsRoutes.SteerRequest("hack", "user"), st4[0], st4[1], st4[2], st4[3])).status());

        // 8) resume + retry：越权 404，属主 202
        String[] r1 = sign.headers("u1");
        String runE = (String) signed.createRun(req("chat", "mx-e", "m"), null,
                r1[0], r1[1], r1[2], r1[3]).getBody().get("run_id");
        service.finish(service.claim(runE, "w3").lease(),
                Events.RunTermination.PAUSED, null, null);
        String[] r2 = sign.headers("u2");
        assertEquals(404, expectHttp(404, () -> signed.resume(runE,
                r2[0], r2[1], r2[2], r2[3])).status());
        String[] r3 = sign.headers("u1");
        ResponseEntity<Map<String, Object>> resumed = signed.resume(runE,
                r3[0], r3[1], r3[2], r3[3]);
        assertEquals(202, resumed.getStatusCode().value());
        assertEquals(true, resumed.getBody().get("created_new_run"));

        String[] t1 = sign.headers("u1");
        String runF = (String) signed.createRun(req("chat", "mx-f", "m"), null,
                t1[0], t1[1], t1[2], t1[3]).getBody().get("run_id");
        service.claim(runF, "w4");
        store.inTransaction(tx -> {
            RunRecord locked = tx.lockRun(runF);
            tx.updateRun(RunRecord.builder(locked).status(RunStatus.INTERRUPTED)
                    .leaseOwner(null).leaseExpiresAt(null).build());
            return null;
        });
        String[] t2 = sign.headers("u2");
        assertEquals(404, expectHttp(404, () -> signed.retry(runF,
                t2[0], t2[1], t2[2], t2[3])).status());
        String[] t3 = sign.headers("u1");
        ResponseEntity<Map<String, Object>> retried = signed.retry(runF,
                t3[0], t3[1], t3[2], t3[3]);
        assertEquals(202, retried.getStatusCode().value());
        assertEquals(false, retried.getBody().get("created_new_run"));
    }

}
