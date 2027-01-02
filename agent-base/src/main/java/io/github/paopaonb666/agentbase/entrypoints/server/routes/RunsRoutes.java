package io.github.paopaonb666.agentbase.entrypoints.server.routes;

import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.RedisKeys;
import io.github.paopaonb666.agentbase.core.ThreadId;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.llm.LlmFactory;
import io.github.paopaonb666.agentbase.core.run.NewRunRequest;
import io.github.paopaonb666.agentbase.core.run.ResumeResult;
import io.github.paopaonb666.agentbase.core.run.RunConflictException;
import io.github.paopaonb666.agentbase.core.run.RunKind;
import io.github.paopaonb666.agentbase.core.run.RunNotFoundException;
import io.github.paopaonb666.agentbase.core.run.RunQuotaExceededException;
import io.github.paopaonb666.agentbase.core.run.RunRecord;
import io.github.paopaonb666.agentbase.core.run.RunService;
import io.github.paopaonb666.agentbase.core.run.RunStatus;
import io.github.paopaonb666.agentbase.core.run.RunSteer;
import io.github.paopaonb666.agentbase.core.run.RunStore;
import io.github.paopaonb666.agentbase.core.run.UsageRecord;
import io.github.paopaonb666.agentbase.core.storage.ThreadIndexRecord;
import io.github.paopaonb666.agentbase.entrypoints.server.Attachments;
import io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends;
import io.github.paopaonb666.agentbase.entrypoints.server.ErrorCode;
import io.github.paopaonb666.agentbase.entrypoints.server.HttpError;
import io.github.paopaonb666.agentbase.entrypoints.server.MessageSerializers;
import io.github.paopaonb666.agentbase.entrypoints.server.MiddlewareFilters;
import io.github.paopaonb666.agentbase.entrypoints.server.RunEventStream;
import io.github.paopaonb666.agentbase.entrypoints.server.RunEventsExpiredException;
import io.github.paopaonb666.agentbase.entrypoints.server.RunInlineDispatcher;
import io.github.paopaonb666.agentbase.entrypoints.server.RunLiveBridge;
import io.github.paopaonb666.agentbase.extensions.redissvc.RedisService;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Run 协议面（W4 v3 §3/§4/§6.4）：POST/GET /v1/runs、详情、/events（提交
 * 视图 SSE + 静默巡检 + 410 events_expired）、cancel/steer/resume/retry、
 * /v1/runs/{id}/usage 与 /v1/usage。属主掩蔽：非属主/不存在一律 404 not_found。
 */
@RestController
public class RunsRoutes {

    private static final Logger LOG = LoggerFactory.getLogger(RunsRoutes.class);
    private static final Pattern TZ_PATTERN = Pattern.compile("^(UTC|[+-](0\\d|1[0-4]):[0-5]\\d)$");

    private final AgentRuntime runtime;
    private final AuthBackends.AuthBackend auth;
    private RunInlineDispatcher dispatcher;
    private final ConcurrentHashMap<String, LocalIdem> localIdem = new ConcurrentHashMap<>();

    private record LocalIdem(String value, long expiresAtMillis) {
    }

    private record IdemContext(String key, String fingerprint, String pendingValue, int ttl,
                               RunRecord replayRun) {
    }

    @org.springframework.beans.factory.annotation.Autowired
    public RunsRoutes(AgentRuntime runtime, AuthBackends.AuthBackend auth) {
        this(runtime, auth, null);
    }

    public RunsRoutes(AgentRuntime runtime, AuthBackends.AuthBackend auth,
                      RunInlineDispatcher dispatcher) {
        this.runtime = runtime;
        this.auth = auth;
        this.dispatcher = dispatcher;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDispatcher(RunInlineDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    public record CreateRunRequest(String module,
                                   @com.fasterxml.jackson.annotation.JsonAlias("thread_id") String threadId,
                                   String message,
                                   List<String> attachments,
                                   String mode,
                                   String profile,
                                   @com.fasterxml.jackson.annotation.JsonAlias("parent_node_id") String parentNodeId,
                                   Boolean regenerate,
                                   @com.fasterxml.jackson.annotation.JsonProperty("wait") Boolean waitFlag) {
    }

    public record SteerRequest(String content, String kind) {
    }

    private RunStore store() {
        RunStore store = runtime.runStore();
        if (store == null) {
            throw new HttpError(503, ErrorCode.STORAGE_UNAVAILABLE, "run store 未启用");
        }
        return store;
    }

    private RunService service() {
        return new RunService(store(), runtime.settings());
    }

    private String user(String userId, String sig, String ts, String nonce) {
        return auth.authenticate(userId, sig, ts, nonce, runtime.settings());
    }

    private RunRecord ownedRun(String runId, String userId) {
        RunRecord run = store().findRun(runId).orElse(null);
        String tenant = io.github.paopaonb666.agentbase.core.security.TenantContext.current().tenantId();
        if (run == null || !run.userId().equals(userId)
                || (tenant != null && !tenant.isBlank() && !tenant.equals(run.tenantId()))) {
            throw new HttpError(404, ErrorCode.NOT_FOUND, "run 不存在：" + runId);
        }
        return run;
    }

    private static HttpError conflict(RunConflictException e) {
        return new HttpError(409, ErrorCode.RUN_CONFLICT, e.getMessage());
    }

    private static String iso(Instant instant) {
        return instant == null ? null : instant.toString();
    }

    private static Map<String, Object> runView(RunRecord run) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("run_id", run.runId());
        view.put("thread_id", run.threadId());
        view.put("module", run.module());
        view.put("graph_module", run.graphModule());
        view.put("kind", run.kind().name().toLowerCase(java.util.Locale.ROOT));
        view.put("mode", run.mode());
        view.put("profile", run.profile());
        view.put("status", run.status().wire());
        view.put("attempt", run.attempt());
        view.put("outcome", run.outcome());
        view.put("error_code", run.errorCode());
        view.put("error_message", run.errorMessage());
        view.put("resume_of", run.resumeOf());
        view.put("created_at", iso(run.createdAt()));
        view.put("started_at", iso(run.startedAt()));
        view.put("ended_at", iso(run.endedAt()));
        view.put("queued_at", iso(run.queuedAt()));
        view.put("cancel_requested_at", iso(run.cancelRequestedAt()));
        view.put("finalized_at", iso(run.finalizedAt()));
        Long duration = null;
        if (run.endedAt() != null) {
            Instant start = run.startedAt() != null ? run.startedAt() : run.createdAt();
            if (start != null) {
                duration = Math.max(0L, Duration.between(start, run.endedAt()).toMillis());
            }
        }
        view.put("duration_ms", duration);
        view.put("llm_calls", run.llmCalls());
        view.put("prompt_tokens", run.promptTokens());
        view.put("completion_tokens", run.completionTokens());
        view.put("events_pruned_before_seq", run.eventsPrunedBeforeSeq());
        return view;
    }

    private static Map<String, Object> usageView(UsageRecord u) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", u.id());
        view.put("run_id", u.runId());
        view.put("module", u.module());
        view.put("thread_id", u.threadId());
        view.put("source", u.source());
        view.put("profile", u.profile());
        view.put("model", u.model());
        view.put("prompt_tokens", u.promptTokens());
        view.put("completion_tokens", u.completionTokens());
        view.put("total_tokens", u.totalTokens());
        view.put("duration_ms", u.durationMs());
        view.put("ok", u.ok());
        view.put("fallback_index", u.fallbackIndex());
        view.put("error_kind", u.errorKind());
        view.put("attempt", u.attempt());
        view.put("created_at", iso(u.createdAt()));
        return view;
    }

    @PostMapping(value = "/v1/runs", produces = "application/json")
    public ResponseEntity<Map<String, Object>> createRun(
            @RequestBody CreateRunRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
            @RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
            @RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
            @RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader) {
        String userId = user(userIdHeader, sigHeader, tsHeader, nonceHeader);
        IdemContext idem = idemLookup(userId, idempotencyKey, body);
        if (idem != null && idem.replayRun() != null) {
            return created(idem.replayRun());
        }
        String module = body.module() == null ? "" : body.module().trim();
        if (module.isEmpty()) {
            throw new HttpError(422, ErrorCode.VALIDATION, "module 不能为空");
        }
        if (!runtime.modules().containsKey(module)) {
            throw new HttpError(404, ErrorCode.NOT_FOUND, "模块不存在：" + module);
        }
        String message = body.message() == null ? "" : body.message();
        if (message.length() > 100_000) {
            throw new HttpError(422, ErrorCode.VALIDATION, "message 最多 100000 字符");
        }
        boolean regenerate = Boolean.TRUE.equals(body.regenerate());
        if (!regenerate && message.strip().isEmpty()) {
            throw new HttpError(400, ErrorCode.BAD_REQUEST, "消息不能为空");
        }
        String rawThreadId = body.threadId();
        if (rawThreadId != null && (rawThreadId.length() > 128
                || !rawThreadId.matches("(?U)^[\\w.-]+$"))) {
            throw new HttpError(422, ErrorCode.VALIDATION, "thread_id 格式非法（[\\w.-]{1,128}）");
        }
        List<String> attachments = body.attachments() == null ? List.of() : body.attachments();
        if (attachments.size() > 5) {
            throw new HttpError(422, ErrorCode.VALIDATION, "attachments 最多 5 个");
        }
        String mode = body.mode() == null ? "chat" : body.mode();
        String profile = body.profile() == null ? "main" : body.profile();
        if (!AgentsRoutes.MODES.contains(mode)) {
            throw new HttpError(422, ErrorCode.VALIDATION, "mode 必须是 " + String.join("|", AgentsRoutes.MODES));
        }
        if (!LlmFactory.PROFILES.contains(profile)) {
            throw new HttpError(422, ErrorCode.VALIDATION, "profile 必须是 " + String.join("|", LlmFactory.PROFILES));
        }
        boolean hasPlanner = runtime.modules().containsKey("planner");
        boolean usePlan = "plan".equals(mode)
                || ("auto".equals(mode) && hasPlanner
                && (message.length() > 200 || !attachments.isEmpty()));
        if ("plan".equals(mode) && !hasPlanner) {
            throw new HttpError(503, ErrorCode.MODULE_UNAVAILABLE, "planner 模块未启用");
        }
        String graphModule = usePlan ? "planner" : module;
        String userThreadId = rawThreadId != null && !rawThreadId.isEmpty()
                ? rawThreadId : io.github.paopaonb666.agentbase.extensions.Observability.newRequestId();
        String fullThreadId = new ThreadId(module, userThreadId).toString();
        List<String> effectiveAttachments = regenerate ? List.of() : dedupeAttachments(attachments);
        List<Map<String, Object>> attachmentsMeta = List.of();
        dev.langchain4j.data.message.UserMessage treeHuman = null;
        if (!effectiveAttachments.isEmpty()) {
            List<io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileInfo> infos =
                    RunInputs.loadAttachments(runtime, userId, effectiveAttachments);
            attachmentsMeta = RunInputs.attachmentMeta(infos);
            List<Map<String, Object>> imageParts = new ArrayList<>();
            for (var info : infos) {
                if (MessageSerializers.IMAGE_STORED_FORMATS.contains(info.format())) {
                    Map<String, Object> meta = new LinkedHashMap<>();
                    meta.put("content", info.content());
                    meta.put("format", info.format());
                    imageParts.add(meta);
                }
            }
            treeHuman = Attachments.humanMessage(message, imageParts);
        }
        if (idem != null) {
            if (!idemClaim(idem)) {
                RunRecord replay = idemReplayAfterRace(idem, userId, body);
                if (replay != null) {
                    return created(replay);
                }
                throw new HttpError(409, ErrorCode.IDEMPOTENCY_CONFLICT,
                        "该 Idempotency-Key 的请求正在处理中");
            }
        }
        String runId = io.github.paopaonb666.agentbase.core.run.RunIds.newRunId();
        RunTreeTurns.Prepared prepared;
        try {
            prepared = RunTreeTurns.prepare(runtime, module, graphModule, fullThreadId,
                    userThreadId, userId, runId, message, treeHuman, body.parentNodeId(),
                    regenerate, attachmentsMeta);
        } catch (RuntimeException e) {
            releaseIdem(idem);
            throw e;
        }
        RunRecord run;
        try {
            NewRunRequest newRun = new NewRunRequest(runId, userId, module, graphModule,
                    fullThreadId, RunKind.INVOKE, mode, profile, prepared.turnNodeId());
            io.github.paopaonb666.agentbase.core.run.RunInput input =
                    new io.github.paopaonb666.agentbase.core.run.RunInput(runId, message,
                            effectiveAttachments, body.parentNodeId(), regenerate);
            run = service().createRun(newRun, input);
        } catch (RunConflictException e) {
            RunTreeTurns.rollback(runtime, fullThreadId, prepared);
            releaseIdem(idem);
            throw conflict(e);
        } catch (RunQuotaExceededException e) {
            RunTreeTurns.rollback(runtime, fullThreadId, prepared);
            releaseIdem(idem);
            throw new HttpError(429, ErrorCode.RATE_LIMITED, e.getMessage());
        } catch (RuntimeException e) {
            RunTreeTurns.rollback(runtime, fullThreadId, prepared);
            releaseIdem(idem);
            throw e;
        }
        completeIdem(idem, run.runId());
        if (dispatcher != null) {
            dispatcher.submit(run.runId());
        }
        return created(run);
    }

    /** 旧五参入口（测试/内部调用兼容）；HTTP 映射走上面的六参方法。 */
    public ResponseEntity<Map<String, Object>> createRun(
            CreateRunRequest body,
            String userIdHeader, String sigHeader, String tsHeader, String nonceHeader) {
        return createRun(body, null, userIdHeader, sigHeader, tsHeader, nonceHeader);
    }

    private static List<String> dedupeAttachments(List<String> attachments) {
        if (attachments == null || attachments.isEmpty()) {
            return List.of();
        }
        java.util.LinkedHashSet<String> unique = new java.util.LinkedHashSet<>();
        for (String id : attachments) {
            if (id != null) {
                unique.add(id);
            }
        }
        return new ArrayList<>(unique);
    }

    private static ResponseEntity<Map<String, Object>> created(RunRecord run) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("run_id", run.runId());
        out.put("thread_id", run.threadId());
        out.put("status", run.status().wire());
        out.put("attempt", run.attempt());
        return ResponseEntity.status(202).body(out);
    }

    /**
     * v3 §7.3：POST /v1/runs 的 Idempotency-Key 以 (user_id, key) 存 run_id
     * 指针；同体重放返回同一 202（状态取当前真实值），异体/处理中 409。
     */
    private IdemContext idemLookup(String userId, String rawKey, CreateRunRequest body) {
        if (rawKey == null || rawKey.strip().isEmpty() || !runtime.settings().idempotency.enabled) {
            return null;
        }
        String keyValue = rawKey.strip();
        if (!MiddlewareFilters.validIdempotencyKey(keyValue)) {
            throw new HttpError(400, ErrorCode.BAD_REQUEST,
                    "Idempotency-Key 非法：仅允许字母/数字/点/下划线/冒号/连字符，1-128 字符");
        }
        String key = RedisKeys.idempotency("POST /v1/runs:" + keyValue, userId);
        String fingerprint = fingerprint(body);
        String existing = idemGet(key);
        if (existing != null && !existing.isEmpty()) {
            IdemLookup replay = inspectExisting(key, fingerprint, existing);
            if (replay.replayRun() != null) {
                return new IdemContext(key, fingerprint, null, 0, replay.replayRun());
            }
            if (replay.conflict()) {
                throw new HttpError(409, ErrorCode.IDEMPOTENCY_CONFLICT,
                        "该 Idempotency-Key 的请求已完成或正在处理中，且请求内容不一致");
            }
            // 指针指向的 run 已不存在：释放陈旧占位，按新请求处理。
            idemReleaseKey(key);
        }
        return new IdemContext(key, fingerprint, "pending:" + fingerprint,
                runtime.settings().idempotency.ttlSeconds, null);
    }

    private record IdemLookup(RunRecord replayRun, boolean conflict) {
    }

    private IdemLookup inspectExisting(String key, String fingerprint, String existing) {
        if (existing.startsWith("pending:")) {
            return new IdemLookup(null, true);
        }
        String[] parts = existing.split(":", 3);
        if (parts.length < 3 || !"done".equals(parts[0])) {
            return new IdemLookup(null, true);
        }
        if (!fingerprint.equals(parts[1])) {
            return new IdemLookup(null, true);
        }
        RunRecord run = store().findRun(parts[2]).orElse(null);
        if (run == null) {
            return new IdemLookup(null, false);
        }
        return new IdemLookup(run, false);
    }

    private RunRecord idemReplayAfterRace(IdemContext idem, String userId, CreateRunRequest body) {
        String existing = idemGet(idem.key());
        if (existing == null) {
            return null;
        }
        IdemLookup replay = inspectExisting(idem.key(), idem.fingerprint(), existing);
        return replay.replayRun();
    }

    private boolean idemClaim(IdemContext idem) {
        RedisService redis = runtime.redis();
        if (redis != null) {
            try {
                if (redis.setNx(idem.key(), idem.pendingValue(), idem.ttl())) {
                    return true;
                }
                return false;
            } catch (RuntimeException e) {
                LOG.warn("runs: idempotency Redis 不可用，退化进程内占位：{}", e.toString());
            }
        }
        long now = System.currentTimeMillis();
        LocalIdem existing = localIdem.get(idem.key());
        if (existing != null && existing.expiresAtMillis() > now) {
            return false;
        }
        localIdem.put(idem.key(), new LocalIdem(idem.pendingValue(), now + idem.ttl() * 1000L));
        return true;
    }

    private String idemGet(String key) {
        RedisService redis = runtime.redis();
        if (redis != null) {
            try {
                return redis.get(key);
            } catch (RuntimeException e) {
                LOG.warn("runs: idempotency Redis 读取失败，退化进程内占位：{}", e.toString());
            }
        }
        LocalIdem entry = localIdem.get(key);
        if (entry == null) {
            return null;
        }
        if (entry.expiresAtMillis() <= System.currentTimeMillis()) {
            localIdem.remove(key, entry);
            return null;
        }
        return entry.value();
    }

    private void completeIdem(IdemContext idem, String runId) {
        if (idem == null) {
            return;
        }
        String value = "done:" + idem.fingerprint() + ":" + runId;
        RedisService redis = runtime.redis();
        if (redis != null) {
            try {
                redis.setEx(idem.key(), value, idem.ttl());
                return;
            } catch (RuntimeException e) {
                LOG.warn("runs: idempotency Redis 写回失败：{}", e.toString());
            }
        }
        localIdem.put(idem.key(), new LocalIdem(value, System.currentTimeMillis() + idem.ttl() * 1000L));
    }

    private void releaseIdem(IdemContext idem) {
        if (idem == null) {
            return;
        }
        idemReleaseKey(idem.key());
    }

    private void idemReleaseKey(String key) {
        RedisService redis = runtime.redis();
        if (redis != null) {
            try {
                redis.delete(key);
            } catch (RuntimeException e) {
                LOG.warn("runs: idempotency Redis 释放失败：{}", e.toString());
            }
        }
        localIdem.remove(key);
    }

    private static String fingerprint(CreateRunRequest body) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(String.valueOf(body).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16))
                        .append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    @GetMapping(value = "/v1/runs", produces = "application/json")
    public Map<String, Object> listRuns(
            @RequestParam(value = "thread_id", required = false) String threadId,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) String limitRaw,
            @RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
            @RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
            @RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
            @RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader) {
        String userId = user(userIdHeader, sigHeader, tsHeader, nonceHeader);
        int limit = 20;
        if (limitRaw != null && !limitRaw.isBlank()) {
            try {
                limit = Integer.parseInt(limitRaw);
            } catch (NumberFormatException e) {
                throw new HttpError(422, ErrorCode.VALIDATION, "limit 必须是整数");
            }
            if (limit < 1 || limit > 100) {
                throw new HttpError(422, ErrorCode.VALIDATION, "limit 必须在 1..100");
            }
        }
        if (status != null && !status.isBlank()) {
            try {
                RunStatus.fromWire(status);
            } catch (IllegalArgumentException e) {
                throw new HttpError(422, ErrorCode.VALIDATION, "status 非法：" + status);
            }
            status = status.trim().toLowerCase(java.util.Locale.ROOT);
        }
        String beforeRunId = null;
        if (cursor != null && !cursor.isBlank()) {
            try {
                beforeRunId = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                throw new HttpError(422, ErrorCode.VALIDATION, "cursor 非法");
            }
        }
        List<RunRecord> runs = store().listRunsByUser(userId, threadId, status, beforeRunId, limit);
        List<Map<String, Object>> items = new ArrayList<>();
        for (RunRecord run : runs) {
            items.add(runView(run));
        }
        String nextCursor = runs.size() == limit
                ? Base64.getUrlEncoder().withoutPadding().encodeToString(
                runs.get(runs.size() - 1).runId().getBytes(StandardCharsets.UTF_8))
                : null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("next_cursor", nextCursor);
        return out;
    }

    @GetMapping(value = "/v1/runs/{run_id}", produces = "application/json")
    public Map<String, Object> getRun(@PathVariable("run_id") String runId,
                                      @RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
                                      @RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
                                      @RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
                                      @RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader) {
        String userId = user(userIdHeader, sigHeader, tsHeader, nonceHeader);
        return runView(ownedRun(runId, userId));
    }

    @GetMapping(value = "/v1/runs/{run_id}/events", produces = "text/event-stream")
    public SseEmitter events(@PathVariable("run_id") String runId,
                             @RequestParam(value = "after_seq", required = false) String afterSeqRaw,
                             @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
                             @RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
                             @RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
                             @RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
                             @RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader,
                             HttpServletResponse response) {
        String userId = user(userIdHeader, sigHeader, tsHeader, nonceHeader);
        RunRecord run = ownedRun(runId, userId);
        long afterSeq = parseAfterSeq(afterSeqRaw, lastEventId);
        if (run.eventsPrunedBeforeSeq() > afterSeq) {
            throw new RunEventsExpiredException(run.eventsPrunedBeforeSeq());
        }
        Settings.RunSettings runSettings = runtime.settings().run;
        RunEventStream.SubscriberLease lease =
                RunEventStream.acquire(userId, runSettings.sseMaxPerUser, runtime.redis());
        if (lease == null) {
            response.setHeader("Retry-After", "60");
            throw new HttpError(429, ErrorCode.RATE_LIMITED,
                    "SSE 订阅数超限（每用户上限 " + runSettings.sseMaxPerUser + "）");
        }
        try {
            RunEventStream stream = new RunEventStream(store(), runSettings);
            RunLiveBridge bridge = new RunLiveBridge(runSettings, runtime.redis(), store(), stream);
            return bridge.open(run, afterSeq, new SseEmitter(0L), userId, lease);
        } catch (RuntimeException e) {
            lease.release();
            throw e;
        }
    }

    private static long parseAfterSeq(String afterSeqRaw, String lastEventId) {
        String raw = afterSeqRaw != null && !afterSeqRaw.isBlank() ? afterSeqRaw
                : (lastEventId != null && !lastEventId.isBlank() ? lastEventId : null);
        if (raw == null) {
            return 0L;
        }
        if (raw.length() > 20 || !raw.matches("\\d+")) {
            throw new HttpError(400, ErrorCode.BAD_REQUEST, "invalid_after_seq");
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new HttpError(400, ErrorCode.BAD_REQUEST, "invalid_after_seq");
        }
    }

    @PostMapping(value = "/v1/runs/{run_id}/cancel", produces = "application/json")
    public Map<String, Object> cancel(@PathVariable("run_id") String runId,
                                      @RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
                                      @RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
                                      @RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
                                      @RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader) {
        String userId = user(userIdHeader, sigHeader, tsHeader, nonceHeader);
        try {
            RunRecord run = service().cancel(runId, userId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("run_id", run.runId());
            out.put("status", run.status() == RunStatus.RUNNING ? "cancelling" : run.status().wire());
            out.put("cancel_requested", true);
            return out;
        } catch (RunNotFoundException e) {
            throw new HttpError(404, ErrorCode.NOT_FOUND, "run 不存在：" + runId);
        } catch (RunConflictException e) {
            throw conflict(e);
        }
    }

    @PostMapping(value = "/v1/runs/{run_id}/steer", produces = "application/json")
    public Map<String, Object> steer(@PathVariable("run_id") String runId,
                                     @RequestBody(required = false) SteerRequest body,
                                     @RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
                                     @RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
                                     @RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
                                     @RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader) {
        String userId = user(userIdHeader, sigHeader, tsHeader, nonceHeader);
        ownedRun(runId, userId);
        String content = body == null ? null : body.content();
        String kind = body == null || body.kind() == null ? RunSteer.KIND_USER : body.kind();
        try {
            RunSteer steer = service().steer(runId, userId, kind, content);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("run_id", runId);
            out.put("steer_id", steer.id());
            out.put("kind", steer.kind());
            out.put("queued", true);
            return out;
        } catch (RunQuotaExceededException e) {
            throw new HttpError(429, ErrorCode.RATE_LIMITED, e.getMessage());
        } catch (RunConflictException e) {
            throw conflict(e);
        } catch (RunNotFoundException e) {
            throw new HttpError(404, ErrorCode.NOT_FOUND, "run 不存在：" + runId);
        } catch (IllegalArgumentException e) {
            throw new HttpError(422, ErrorCode.VALIDATION, e.getMessage());
        }
    }

    @PostMapping(value = "/v1/runs/{run_id}/resume", produces = "application/json")
    public ResponseEntity<Map<String, Object>> resume(@PathVariable("run_id") String runId,
                                                      @RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
                                                      @RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
                                                      @RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
                                                      @RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader) {
        return resumeInternal(runId, userIdHeader, sigHeader, tsHeader, nonceHeader, false);
    }

    @PostMapping(value = "/v1/runs/{run_id}/retry", produces = "application/json")
    public ResponseEntity<Map<String, Object>> retry(@PathVariable("run_id") String runId,
                                                     @RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
                                                     @RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
                                                     @RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
                                                     @RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader) {
        return resumeInternal(runId, userIdHeader, sigHeader, tsHeader, nonceHeader, true);
    }

    private ResponseEntity<Map<String, Object>> resumeInternal(String runId, String userIdHeader,
                                                               String sigHeader, String tsHeader,
                                                               String nonceHeader, boolean retryOnly) {
        String userId = user(userIdHeader, sigHeader, tsHeader, nonceHeader);
        RunRecord before = ownedRun(runId, userId);
        if (retryOnly && before.status() != RunStatus.INTERRUPTED) {
            throw new HttpError(409, ErrorCode.RUN_CONFLICT, "仅 interrupted run 可 retry");
        }
        try {
            ResumeResult result = service().resume(runId, userId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("run_id", result.run().runId());
            out.put("thread_id", result.run().threadId());
            out.put("status", result.run().status().wire());
            out.put("created_new_run", result.createdNewRun());
            out.put("resume_of", result.createdNewRun() ? runId : null);
            return ResponseEntity.status(202).body(out);
        } catch (RunNotFoundException e) {
            throw new HttpError(404, ErrorCode.NOT_FOUND, "run 不存在：" + runId);
        } catch (RunConflictException e) {
            throw conflict(e);
        }
    }

    @GetMapping(value = "/v1/runs/{run_id}/usage", produces = "application/json")
    public Map<String, Object> runUsage(@PathVariable("run_id") String runId,
                                        @RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
                                        @RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
                                        @RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
                                        @RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader) {
        String userId = user(userIdHeader, sigHeader, tsHeader, nonceHeader);
        ownedRun(runId, userId);
        List<Map<String, Object>> items = new ArrayList<>();
        for (UsageRecord record : store().listUsageByRun(runId)) {
            if (userId.equals(record.userId())) {
                items.add(usageView(record));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("run_id", runId);
        out.put("items", items);
        return out;
    }

    @GetMapping(value = "/v1/usage", produces = "application/json")
    public Map<String, Object> usage(@RequestParam(value = "since", required = false) String sinceRaw,
                                     @RequestParam(value = "until", required = false) String untilRaw,
                                     @RequestParam(value = "group_by", required = false) String groupBy,
                                     @RequestParam(value = "tz", required = false) String tzRaw,
                                     @RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
                                     @RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
                                     @RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
                                     @RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader) {
        String userId = user(userIdHeader, sigHeader, tsHeader, nonceHeader);
        Instant since = parseInstant("since", sinceRaw);
        Instant until = parseInstant("until", untilRaw);
        if (since != null && until != null && until.isBefore(since)) {
            throw new HttpError(422, ErrorCode.VALIDATION, "until 必须不早于 since");
        }
        if (groupBy != null && !groupBy.isBlank()
                && !"day".equals(groupBy) && !"model".equals(groupBy) && !"provider".equals(groupBy)) {
            throw new HttpError(422, ErrorCode.VALIDATION, "group_by 仅支持 day|model|provider");
        }
        String tz = tzRaw == null || tzRaw.isBlank() ? "UTC" : tzRaw.trim();
        if (!TZ_PATTERN.matcher(tz).matches()) {
            throw new HttpError(422, ErrorCode.VALIDATION, "tz 非法（UTC 或 ±HH:MM，±14:00 内）");
        }
        ZoneOffset offset = "UTC".equals(tz) ? ZoneOffset.UTC : ZoneOffset.of(tz);
        List<Map<String, Object>> items = new ArrayList<>();
        Map<String, long[]> buckets = new TreeMap<>();
        Map<String, long[]> groupBuckets = new TreeMap<>();
        String configuredProvider = runtime == null || runtime.settings() == null
                ? "" : String.valueOf(runtime.settings().llm.provider);
        for (UsageRecord record : store().listUsageByUser(userId, 10_000)) {
            if (!userId.equals(record.userId())) {
                continue;
            }
            if (since != null && (record.createdAt() == null || record.createdAt().isBefore(since))) {
                continue;
            }
            if (until != null && (record.createdAt() == null || record.createdAt().isAfter(until))) {
                continue;
            }
            items.add(usageView(record));
            if ("model".equals(groupBy) || "provider".equals(groupBy)) {
                String key = "model".equals(groupBy) ? record.model() : providerOf(record.model(), configuredProvider);
                long[] agg = groupBuckets.computeIfAbsent(key == null || key.isBlank() ? "unknown" : key,
                        k -> new long[4]);
                agg[0] += record.promptTokens();
                agg[1] += record.completionTokens();
                agg[2] += record.totalTokens();
                agg[3] += 1;
            }
            if ("day".equals(groupBy)) {
                String day = record.createdAt() == null ? "unknown"
                        : record.createdAt().atOffset(offset).toLocalDate().toString();
                long[] agg = buckets.computeIfAbsent(day, k -> new long[4]);
                agg[0] += record.promptTokens();
                agg[1] += record.completionTokens();
                agg[2] += record.totalTokens();
                agg[3] += 1;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("user_id", userId);
        out.put("since", iso(since));
        out.put("until", iso(until));
        out.put("group_by", groupBy == null || groupBy.isBlank() ? null : groupBy);
        out.put("tz", tz);
        out.put("items", items);
        List<Map<String, Object>> daily = new ArrayList<>();
        if ("day".equals(groupBy)) {
            for (Map.Entry<String, long[]> e : buckets.entrySet()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("day", e.getKey());
                row.put("prompt_tokens", e.getValue()[0]);
                row.put("completion_tokens", e.getValue()[1]);
                row.put("total_tokens", e.getValue()[2]);
                row.put("llm_calls", e.getValue()[3]);
                daily.add(row);
            }
        }
        out.put("daily", daily);
        List<Map<String, Object>> groups = new ArrayList<>();
        for (Map.Entry<String, long[]> e : groupBuckets.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("model".equals(groupBy) ? "model" : "provider", e.getKey());
            row.put("prompt_tokens", e.getValue()[0]);
            row.put("completion_tokens", e.getValue()[1]);
            row.put("total_tokens", e.getValue()[2]);
            row.put("llm_calls", e.getValue()[3]);
            groups.add(row);
        }
        out.put("groups", groups);
        return out;
    }

    private static String providerOf(String model, String configured) {
        if (model == null || model.isBlank()) {
            return configured == null || configured.isBlank() ? "unknown" : configured;
        }
        int idx = model.indexOf('/');
        if (idx < 0) idx = model.indexOf(':');
        return idx > 0 ? model.substring(0, idx) : (configured == null || configured.isBlank() ? model : configured);
    }

    private static Instant parseInstant(String name, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new HttpError(422, ErrorCode.VALIDATION, name + " 必须是 ISO-8601 UTC 时间");
        }
    }
}
