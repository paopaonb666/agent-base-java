package io.github.paopaonb666.agentbase.entrypoints.server.routes;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.llm.LlmFactory;
import io.github.paopaonb666.agentbase.entrypoints.server.Background;
import io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends;
import io.github.paopaonb666.agentbase.entrypoints.server.ErrorCode;
import io.github.paopaonb666.agentbase.entrypoints.server.HttpError;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.extensions.Metrics;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 系统端点：健康探针、Prometheus 指标、模块清单。
 * 对应 Python 侧 {@code routes/system.py}。
 */
@RestController
public class SystemRoutes {

    private static final Logger LOG = LoggerFactory.getLogger(SystemRoutes.class);

    // 模型端点探活（/health）：成功结果 TTL 缓存 30s，避免每个探活请求
    // 都打真实网络；失败结果不缓存（#206「或穿透」口径——provider 刚挂
    // 时 /health 没有说谎窗口，每次 health 都复检）。
    private static final double MODEL_PROBE_TTL_SECONDS = 30.0;
    private static final double MODEL_PROBE_TIMEOUT_SECONDS = 3.0;

    /** 探活结果缓存：{base_url: (monotonic 时间, 结果)}（进程级单例口径）。 */
    private static final Map<String, Map.Entry<Double, String>> MODEL_PROBE_CACHE =
            new LinkedHashMap<>();

    /** /models 拉取器（可测性分离：测试注入假应答）。 */
    interface ModelsFetcher {
        java.net.http.HttpResponse<String> fetch(String url, String apiKey) throws Exception;

        /** 带超时（毫秒）的拉取；旧实现只需覆盖两参版本即可保持兼容。 */
        default java.net.http.HttpResponse<String> fetch(String url, String apiKey, long timeoutMs)
                throws Exception {
            return fetch(url, apiKey);
        }
    }

    private static final ModelsFetcher DEFAULT_FETCHER = new ModelsFetcher() {
        @Override
        public java.net.http.HttpResponse<String> fetch(String url, String apiKey) throws Exception {
            return fetch(url, apiKey, (long) (MODEL_PROBE_TIMEOUT_SECONDS * 1000));
        }

        @Override
        public java.net.http.HttpResponse<String> fetch(String url, String apiKey, long timeoutMs)
                throws Exception {
            java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
                    .connectTimeout(java.time.Duration.ofMillis(timeoutMs))
                    .build();
            java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(url))
                    .header("Authorization", "Bearer " + apiKey)
                    .timeout(java.time.Duration.ofMillis(timeoutMs))
                    .GET().build();
            return client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
        }
    };

    private final AgentRuntime runtime;
    /** 审查 F-05：诊断导出面接统一鉴权入口（与其他端点同款身份解析）。 */
    private final io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends.AuthBackend auth;
    /** 事件触发器（ADR-007）：未启用时 holder 为 null 或 scheduler 为 null。 */
    private final io.github.paopaonb666.agentbase.extensions.scheduler.SchedulerHolder schedulerHolder;
    /** inline 模式 fork 新 run 的进程内执行器（queue 模式 submit 为 no-op）。 */
    private io.github.paopaonb666.agentbase.entrypoints.server.RunInlineDispatcher runDispatcher;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRunDispatcher(io.github.paopaonb666.agentbase.entrypoints.server.RunInlineDispatcher dispatcher) {
        this.runDispatcher = dispatcher;
    }

    public SystemRoutes(AgentRuntime runtime,
                        io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends.AuthBackend auth) {
        this(runtime, auth, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public SystemRoutes(AgentRuntime runtime,
                        io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends.AuthBackend auth,
                        io.github.paopaonb666.agentbase.extensions.scheduler.SchedulerHolder schedulerHolder) {
        this.runtime = runtime;
        this.auth = auth;
        this.schedulerHolder = schedulerHolder;
    }

    /**
     * 探测 openai 兼容端点（成功 TTL 缓存，失败穿透）。ok 需要同时满足：
     * 2xx 且响应体是含 {@code data} 数组的 JSON（#205——200 错误页/网关
     * 502/404 都不再冒充健康）；失败结果带原因（错误页/网关故障/网络
     * 异常三类可区分，进 health 明细）且不缓存——故障恢复立即可见。
     */
    static String probeModel(Settings settings) {
        return probeModel(settings, DEFAULT_FETCHER);
    }

    static String probeModel(Settings settings, ModelsFetcher fetcher) {
        String baseUrl = settings.llm.baseUrl;
        double now = System.nanoTime() / 1_000_000_000.0;
        synchronized (MODEL_PROBE_CACHE) {
            var hit = MODEL_PROBE_CACHE.get(baseUrl);
            if (hit != null && "ok".equals(hit.getValue())
                    && now - hit.getKey() < MODEL_PROBE_TTL_SECONDS) {
                return hit.getValue();
            }
        }
        String url = baseUrl.replaceAll("/+$", "") + "/models";
        long timeoutMs = Math.max(100, settings.observability.healthProbeModelTimeoutMs);
        int attempts = Math.max(0, settings.observability.healthProbeModelRetries) + 1;
        String status = "error:net:Unknown";
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                java.net.http.HttpResponse<String> response =
                        fetcher.fetch(url, settings.llm.apiKey.value(), timeoutMs);
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    status = "error:http:" + response.statusCode();
                } else if (!modelsShapeValid(response.body())) {
                    status = "error:shape:not-openai-models";
                } else {
                    status = "ok";
                }
                break;
            } catch (Exception e) {
                status = "error:net:" + e.getClass().getSimpleName();
                if (attempt < attempts) {
                    LOG.debug("health: model probe attempt {} failed for {}: {}",
                            attempt, baseUrl, status);
                }
            }
        }
        if (!"ok".equals(status)) {
            LOG.warn("health: model endpoint probe failed for {}: {}", baseUrl, status);
        } else {
            // 只缓存成功结果（#206 失败穿透）。
            synchronized (MODEL_PROBE_CACHE) {
                MODEL_PROBE_CACHE.put(baseUrl, Map.entry(now, status));
            }
        }
        return status;
    }

    /** OpenAI 兼容 /models 契约：JSON 对象且含 data 数组。 */
    private static boolean modelsShapeValid(String body) {
        try {
            com.fasterxml.jackson.databind.JsonNode root =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(body);
            return root.isObject() && root.has("data") && root.get("data").isArray();
        } catch (Exception e) {
            return false;
        }
    }

    // ── GET /v1/modules：已注册模块清单 ─────────────────────────────────

    @GetMapping("/v1/modules")
    public Map<String, Object> listModules() {
        List<Map<String, Object>> modules = new ArrayList<>();
        runtime.modules().forEach((name, module) -> {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("name", name);
            view.put("description", module.description());
            modules.add(view);
        });
        Map<String, Object> supervisor = new LinkedHashMap<>();
        supervisor.put("name", AgentRuntime.SUPERVISOR_MODULE);
        supervisor.put("description", "多 Agent 协作：把所有已注册模块编排为 sub-agent");
        modules.add(supervisor);
        // invoke 契约发现面（#220）：mode/profile 支持值与路由校验单源同批——
        // 新增 mode/profile 只改一处，前端按此渲染选择器而不是写死字面。
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("modules", modules);
        body.put("modes", AgentsRoutes.MODES);
        body.put("profiles", LlmFactory.PROFILES);
        return body;
    }

    // ── GET /v1/tools：工具自描述清单（A-#34）────────────────────────────

    /**
     * 池内工具的自描述面（排障便利）：名+描述+参数 schema（langchain4j
     * JsonObjectSchema 的渲染形态）——与 /v1/modules 同风格，按名字稳定
     * 排序（#16 specifications() 契约）。池缺席（无工具装配）返回空表。
     */
    @GetMapping("/v1/tools")
    public Map<String, Object> listTools() {
        List<Map<String, Object>> tools = new ArrayList<>();
        var pool = runtime.tools();
        if (pool != null) {
            for (dev.langchain4j.agent.tool.ToolSpecification spec : pool.specifications()) {
                Map<String, Object> view = new LinkedHashMap<>();
                view.put("name", spec.name());
                view.put("description", spec.description() == null ? "" : spec.description());
                view.put("parameters", String.valueOf(spec.parameters()));
                tools.add(view);
            }
        }
        return Map.of("tools", tools);
    }

    // ── GET /v1/system/config：诊断配置导出（A-#118，敏感键已掩码）──────

    /**
     * 诊断配置导出（A-#118，审查 F-05 加固）：接统一鉴权入口——development
     * 无 secret 时 default 用户放行（行为不变）；production 配 secret 后
     * 未签名 401。Secret 族逐键掩码与字段级脱敏（redis.url 的 userinfo /
     * mcp env 值）在 {@code Settings.exportForDiagnostics} 内做。
     */
    @GetMapping("/v1/system/config")
    public Map<String, Object> configDiagnostics(
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Id", required = false)
            String userIdHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Sig", required = false)
            String sigHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Timestamp", required = false)
            String tsHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Nonce", required = false)
            String nonceHeader) {
        auth.authenticate(userIdHeader, sigHeader, tsHeader, nonceHeader, runtime.settings());
        return runtime.settings().exportForDiagnostics();
    }

    // ── GET /v1/ops/status：运维只读状态（WP4 条目 117） ────────────────

    /**
     * 运维只读状态：队列深度、outbox 积压、缓存/锁指标。需要身份鉴权
     * （与其它用户作用域端点一致）；只读、不触发任何写操作。
     */
    @GetMapping("/v1/ops/status")
    public Map<String, Object> opsStatus(
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Id", required = false)
            String userIdHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Sig", required = false)
            String sigHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Timestamp", required = false)
            String tsHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Nonce", required = false)
            String nonceHeader) {
        String userId = auth.authenticate(userIdHeader, sigHeader, tsHeader, nonceHeader,
                runtime.settings());
        Map<String, Object> queues = new LinkedHashMap<>();
        var taskQueue = runtime.taskQueue();
        queues.put("enabled", taskQueue != null);
        Map<String, Object> depths = new LinkedHashMap<>();
        if (taskQueue != null) {
            try {
                for (Map.Entry<String, io.github.paopaonb666.agentbase.extensions.taskqueue.TaskQueue.Depth> e
                        : taskQueue.refreshDepths().entrySet()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("ready", e.getValue().ready());
                    row.put("consumers", e.getValue().consumers());
                    depths.put(e.getKey(), row);
                }
            } catch (Exception exc) {
                queues.put("error", exc.getClass().getSimpleName() + ": " + exc.getMessage());
            }
        }
        queues.put("depths", depths);
        Map<String, Object> outbox = new LinkedHashMap<>();
        outbox.put("pending", null);
        var store = runtime.threadIndex();
        if (store != null) {
            try {
                long pending = store.countPendingOutboxEvents();
                if (pending >= 0) {
                    outbox.put("pending", pending);
                }
            } catch (Exception exc) {
                outbox.put("error", exc.getClass().getSimpleName() + ": " + exc.getMessage());
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ok");
        body.put("user_id", userId);
        body.put("identity_mode", AuthBackends.identityMode(runtime.settings()));
        body.put("queues", queues);
        body.put("outbox", outbox);
        body.put("cache", Metrics.cache().snapshot());
        body.put("locks", Metrics.locks().snapshot());
        body.put("redis", Map.of("enabled", runtime.redis() != null));
        body.put("task_queue", Map.of("enabled", taskQueue != null));
        var runStore = runtime.runStore();
        if (runStore != null) {
            Map<String, Object> run = new LinkedHashMap<>();
            try {
                var stats = runStore.engineStats();
                run.put("active_runs", stats.activeByStatus());
                run.put("oldest_queued_age", stats.oldestQueuedAgeSeconds());
                run.put("inflight_runs", stats.inflightRuns());
                var outboxStats = runStore.outboxStats();
                run.put("outbox_pending", outboxStats.pending());
                run.put("outbox_dead", outboxStats.dead());
                run.put("last_maintenance_at",
                        io.github.paopaonb666.agentbase.core.run.RunHealth.lastMaintenanceAt());
            } catch (Exception exc) {
                run.put("error", exc.getClass().getSimpleName() + ": " + exc.getMessage());
            }
            body.put("run", run);
            try {
                List<Map<String, Object>> workers = new ArrayList<>();
                long staleSeconds = Math.max(1, runtime.settings().run.heartbeatSeconds) * 3L;
                for (Map<String, Object> w : runStore.listWorkers()) {
                    Map<String, Object> row = new LinkedHashMap<>(w);
                    boolean stale = false;
                    Object hb = w.get("last_heartbeat_at");
                    if (hb != null) {
                        try {
                            stale = java.time.Instant.parse(String.valueOf(hb))
                                    .isBefore(java.time.Instant.now().minusSeconds(staleSeconds));
                        } catch (Exception ignored) {
                        }
                    }
                    row.put("stale", stale);
                    workers.add(row);
                }
                body.put("workers", workers);
            } catch (Exception exc) {
                body.put("workers_error", exc.getClass().getSimpleName() + ": " + exc.getMessage());
            }
        }
        return body;
    }

    // ── GET /health：组件健康；degraded 表示部分失败 ────────────────────

    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, String> components = new LinkedHashMap<>();
        if (runtime.checkpointer() == null) {
            components.put("checkpointer", "unconfigured");
        } else {
            components.put("checkpointer", runtime.checkpointer().healthy() ? "ok" : "error");
        }
        Settings settings = runtime.settings();
        // MySQL 共享池探活（WP4 条目 113）：mysql 后端时出现；池未建立时
        // 回退 checkpointer 状态（对齐 Python rt.mysql_pool is None 分支）。
        if ("mysql".equals(settings.checkpointer.backend)) {
            if (io.github.paopaonb666.agentbase.core.storage.MySqlPools.hasPool(settings)) {
                components.put("mysql", io.github.paopaonb666.agentbase.core.storage.MySqlPools.probe(settings));
            } else {
                components.put("mysql", components.getOrDefault("checkpointer", "error"));
            }
        }
        String key = settings.llm.apiKey.value().strip();
        if (key.isEmpty()) {
            components.put("model", "unconfigured");
        } else if (!settings.llm.baseUrl.startsWith("http://")
                && !settings.llm.baseUrl.startsWith("https://")) {
            components.put("model", "misconfigured");
        } else if (settings.observability.healthProbeModel) {
            // 真实探活由开关控制：探活会打真实网络，默认关闭。
            components.put("model", probeModel(settings));
        } else {
            components.put("model", "ok");
        }
        // 记忆系统：未启用不是降级（组件缺席即可），启用时探存储。
        var memory = runtime.memory();
        if (memory != null) {
            components.put("memory", memory.healthProbe());
        }
        // 快照欠账（#198）：put 失败重试后仍失败的步在内存续跑——这里让
        // 欠账可见（不参与 ok/degraded 判定：存储健康已由 checkpointer 组件
        // 报告，欠账是存储故障的下游痕迹）。
        if (io.github.paopaonb666.agentbase.core.graph.CompiledGraph.persistInDebt()) {
            components.put("snapshot",
                    "debt:" + io.github.paopaonb666.agentbase.core.graph.CompiledGraph.persistDebtSteps());
        }
        // Redis 治理状态外置（ADR-012）：未启用即缺席（同 memory 口径）；
        // 启用时 ping 探活——治理状态共享面损坏要让整体状态变 degraded
        // （对齐 Python routes/system.py 的 redis 组件块）。
        var redis = runtime.redis();
        if (redis != null) {
            try {
                redis.ping();
                components.put("redis", "ok");
            } catch (Exception e) {
                components.put("redis", "error");
            }
        }
        // 任务队列（ADR-017）：未启用即缺席；启用时最近一次连接/发布失败 → error。
        var taskQueue = runtime.taskQueue();
        if (taskQueue != null) {
            components.put("rabbitmq", taskQueue.health());
        }
        // 日志外送队列（ADR-015）：未启用即缺席（同 Redis 口径）；启用时最近
        // 一次连接/发布失败 → error → degraded。队列不可达不阻塞请求，HTTP 仍 200。
        var logQueue = runtime.logQueue();
        if (logQueue != null) {
            components.put("log_queue", logQueue.health());
        }
        // MCP（#29）：启用即承诺——server 断开即 degraded（模型面已缺工具，
        // 惰性重连在下次调用自愈）。未启用组件缺席（与 memory 可选先例同构）。
        var mcpHealth = runtime.mcpServerHealth();
        if (mcpHealth != null) {
            boolean allUp = mcpHealth.values().stream().allMatch(Boolean::booleanValue);
            if (allUp) {
                components.put("mcp", "ok");
            } else {
                String down = mcpHealth.entrySet().stream()
                        .filter(e -> !e.getValue())
                        .map(Map.Entry::getKey)
                        .sorted()
                        .collect(java.util.stream.Collectors.joining(","));
                components.put("mcp", "down:" + down);
            }
        }
        // 事件触发器（ADR-007）：启用时出现；任务连续失败 → degraded。
        var scheduler = schedulerHolder == null ? null : schedulerHolder.scheduler();
        if (scheduler != null) {
            components.put("scheduler", scheduler.health());
        }
        // Run 引擎组件（W3 v3 §6.3）：仅引擎启动后出现（inline 无引擎线程则缺席）。
        components.putAll(io.github.paopaonb666.agentbase.core.run.RunHealth.healthComponents());
        // W5：usage 组件窗口化健康（丢弃/刷盘停滞窗口内才 degraded，波动过去自愈）。
        if (runtime != null && runtime.usageRecorder() != null
                && runtime.usageRecorder().enabled()) {
            components.put("usage", runtime.usageRecorder().healthy() ? "ok" : "degraded");
        }
        // 池水位（#81）：有界池家族的运行计数——工具池（在飞/排队/泄漏累计）、
        // Background 队列。观测数值段，不参与 ok/degraded 判定（与 snapshot
        // debt 同哲学：数值是排障线索，不是健康语义）。
        var pools = new StringBuilder("bg_pending:").append(Background.pending());
        if (runtime.tools() != null) {
            pools.insert(0, "tool:" + runtime.tools().activeThreadCount()
                    + "/" + runtime.tools().queuedCount()
                    + ",leaked:" + runtime.tools().leakedTaskCount() + ",");
        }
        components.put("pools", pools.toString());
        // A-#214：sse 在途水位（在飞/闸门上限）与 threads 活跃数——观测数值
        // 段，不参与 ok/degraded 判定（与 pools 同哲学）。闸门缺席（测试直
        // 构 SystemRoutes）按 0/0 报告。
        var gate = io.github.paopaonb666.agentbase.entrypoints.server.RunGate.active();
        components.put("sse", "inflight:" + (gate == null ? 0 : gate.inFlight())
                + "/" + (gate == null ? 0 : gate.maxConcurrent()));
        components.put("threads", "active:" + io.github.paopaonb666.agentbase.core.graph.RunRegistry.activeCount());
        var runStoreForHealth = runtime.runStore();
        if (runStoreForHealth != null) {
            try {
                long staleSeconds = Math.max(1, settings.run.heartbeatSeconds) * 3L;
                int running = 0;
                int stale = 0;
                for (Map<String, Object> w : runStoreForHealth.listWorkers()) {
                    if (!"running".equals(w.get("status"))) {
                        continue;
                    }
                    boolean isStale = false;
                    Object hb = w.get("last_heartbeat_at");
                    if (hb != null) {
                        try {
                            isStale = java.time.Instant.parse(String.valueOf(hb))
                                    .isBefore(java.time.Instant.now().minusSeconds(staleSeconds));
                        } catch (Exception ignored) {
                        }
                    }
                    if (isStale) {
                        stale++;
                    } else {
                        running++;
                    }
                }
                components.put("run_workers", "running:" + running + ",stale:" + stale);
            } catch (Exception exc) {
                components.put("run_workers", "error");
            }
        }
        boolean modelSoft = settings.observability.healthProbeModelSoft;
        boolean allOk = components.entrySet().stream()
                .filter(e -> !"pools".equals(e.getKey()) && !"sse".equals(e.getKey())
                        && !"threads".equals(e.getKey()) && !"run_workers".equals(e.getKey()))
                .filter(e -> !(modelSoft && "model".equals(e.getKey())))
                .filter(e -> !(modelSoft && "memory".equals(e.getKey())
                        && "degraded".equals(e.getValue())))
                .allMatch(e -> "ok".equals(e.getValue()));
        return Map.of("status", allOk ? "ok" : "degraded", "components", components);
    }

    // ── GET /metrics：Prometheus 文本（HTTP + tool + memory + llm + events + context） ─

    // ── 治理端点（W7–W9）：审计查询/校验、预算查询/设置 ──

    private io.github.paopaonb666.agentbase.core.security.Identity requirePermission(
            String userIdHeader, String sigHeader, String tsHeader, String nonceHeader,
            io.github.paopaonb666.agentbase.core.security.Permission permission) {
        var identity = auth.resolve(userIdHeader, sigHeader, tsHeader, nonceHeader, runtime.settings());
        try {
            io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime.current()
                    .authorization().require(identity, permission);
        } catch (SecurityException e) {
            throw new HttpError(403, ErrorCode.FORBIDDEN, e.getMessage());
        }
        return identity;
    }

    @GetMapping(value = "/v1/audit/events", produces = "application/json")
    public Map<String, Object> auditEvents(
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader,
            @org.springframework.web.bind.annotation.RequestParam(value = "limit", required = false) Integer limit) {
        var identity = requirePermission(userIdHeader, sigHeader, tsHeader, nonceHeader,
                io.github.paopaonb666.agentbase.core.security.Permission.AUDIT_READ);
        var events = io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime.current()
                .audit().list(identity.tenantId(), limit == null ? 50 : Math.max(1, Math.min(limit, 500)));
        return Map.of("events", events, "count", events.size());
    }

    @GetMapping(value = "/v1/audit/verify", produces = "application/json")
    public Map<String, Object> auditVerify(
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader) {
        var identity = requirePermission(userIdHeader, sigHeader, tsHeader, nonceHeader,
                io.github.paopaonb666.agentbase.core.security.Permission.AUDIT_READ);
        boolean ok = io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime.current()
                .audit().verify(identity.tenantId());
        return Map.of("valid", ok, "tenant_id", identity.tenantId());
    }

    @GetMapping(value = "/v1/privacy/export", produces = "application/json")
    public Map<String, Object> privacyExport(
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader) {
        var identity = requirePermission(userIdHeader, sigHeader, tsHeader, nonceHeader,
                io.github.paopaonb666.agentbase.core.security.Permission.MEMORY_READ);
        return new io.github.paopaonb666.agentbase.core.privacy.DataRetentionService(runtime).export(identity);
    }

    @org.springframework.web.bind.annotation.PostMapping(value = "/v1/privacy/erase", produces = "application/json")
    public Map<String, Object> privacyErase(
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader) {
        var identity = requirePermission(userIdHeader, sigHeader, tsHeader, nonceHeader,
                io.github.paopaonb666.agentbase.core.security.Permission.MEMORY_WRITE);
        return new io.github.paopaonb666.agentbase.core.privacy.DataRetentionService(runtime).erase(identity);
    }

    @GetMapping(value = "/v1/budgets", produces = "application/json")
    public Map<String, Object> getBudget(
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader) {
        var identity = requirePermission(userIdHeader, sigHeader, tsHeader, nonceHeader,
                io.github.paopaonb666.agentbase.core.security.Permission.BUDGET_ADMIN);
        var usage = io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime.current()
                .budget().usage(identity);
        return usage.<Map<String, Object>>map(u -> Map.of(
                "tenant_id", identity.tenantId(), "user_id", identity.userId(),
                "used_micros", u.usedMicros(), "reserved_micros", u.reservedMicros(),
                "limit_micros", u.limitMicros())).orElse(Map.of(
                "tenant_id", identity.tenantId(), "user_id", identity.userId(),
                "used_micros", 0L, "reserved_micros", 0L, "limit_micros", 0L));
    }

    @GetMapping(value = "/v1/runs/{run_id}/tool-calls", produces = "application/json")
    public Map<String, Object> runToolCalls(
            @org.springframework.web.bind.annotation.PathVariable("run_id") String runId,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader) {
        var identity = requirePermission(userIdHeader, sigHeader, tsHeader, nonceHeader,
                io.github.paopaonb666.agentbase.core.security.Permission.RUN_READ);
        var recorder = runtime.toolRecorder();
        if (recorder != null) {
            List<Map<String, Object>> calls = recorder.listForRun(runId, 200, 0).stream()
                    .filter(row -> identity.tenantId().equals(String.valueOf(row.get("tenant_id"))))
                    .toList();
            return Map.of("run_id", runId, "tool_calls", calls, "count", calls.size());
        }
        var events = io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime.current()
                .audit().listAll(identity.tenantId()).stream()
                .filter(e -> "tool.call".equals(e.action())
                        && (runId.equals(e.resourceId())
                        || e.payloadJson().contains("\"run_id\":\"" + runId + "\"")))
                .toList();
        return Map.of("run_id", runId, "tool_calls", events, "count", events.size());
    }

    @GetMapping(value = "/v1/tool-calls/{call_id}", produces = "application/json")
    public Map<String, Object> toolCallByCallId(
            @org.springframework.web.bind.annotation.PathVariable("call_id") String callId,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader) {
        var identity = requirePermission(userIdHeader, sigHeader, tsHeader, nonceHeader,
                io.github.paopaonb666.agentbase.core.security.Permission.RUN_READ);
        var recorder = runtime.toolRecorder();
        if (recorder == null) {
            throw new HttpError(404, ErrorCode.NOT_FOUND, "工具调用记录不存在：" + callId);
        }
        return recorder.findByCallId(callId)
                .filter(row -> identity.tenantId().equals(String.valueOf(row.get("tenant_id"))))
                .orElseThrow(() -> new HttpError(404, ErrorCode.NOT_FOUND, "工具调用记录不存在：" + callId));
    }

    @GetMapping(value = "/v1/audit/events/export", produces = "application/x-ndjson")
    public ResponseEntity<String> auditExport(
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader) {
        var identity = requirePermission(userIdHeader, sigHeader, tsHeader, nonceHeader,
                io.github.paopaonb666.agentbase.core.security.Permission.AUDIT_READ);
        String jsonl = io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime.current()
                .audit().exportJsonl(identity.tenantId());
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/x-ndjson"))
                .body(jsonl);
    }

    @GetMapping(value = "/v1/runs/{run_id}/approvals", produces = "application/json")
    public Map<String, Object> runApprovals(
            @org.springframework.web.bind.annotation.PathVariable("run_id") String runId,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader) {
        var identity = requirePermission(userIdHeader, sigHeader, tsHeader, nonceHeader,
                io.github.paopaonb666.agentbase.core.security.Permission.RUN_READ);
        boolean privileged = identity.hasRole("admin") || identity.hasRole("operator");
        var list = io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime.current()
                .approvals().listByRun(runId).stream()
                .filter(a -> identity.tenantId().equals(a.tenantId())
                        && (privileged || identity.userId().equals(a.userId())))
                .toList();
        return Map.of("run_id", runId, "approvals", list, "count", list.size());
    }

    @org.springframework.web.bind.annotation.PostMapping(value = "/v1/runs/{run_id}/approvals/{call_id}", produces = "application/json")
    public Map<String, Object> decideApproval(
            @org.springframework.web.bind.annotation.PathVariable("run_id") String runId,
            @org.springframework.web.bind.annotation.PathVariable("call_id") String callId,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader,
            @org.springframework.web.bind.annotation.RequestBody Map<String, Object> body) {
        var identity = requirePermission(userIdHeader, sigHeader, tsHeader, nonceHeader,
                io.github.paopaonb666.agentbase.core.security.Permission.TOOL_APPROVE);
        var service = io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime.current().approvals();
        var req = service.findByRunCall(runId, callId)
                .orElseThrow(() -> new HttpError(404, ErrorCode.NOT_FOUND, "审批不存在"));
        boolean privileged = identity.hasRole("admin") || identity.hasRole("operator");
        if (!identity.tenantId().equals(req.tenantId())
                || (!privileged && !identity.userId().equals(req.userId()))) {
            throw new HttpError(404, ErrorCode.NOT_FOUND, "审批不存在");
        }
        String decision = body == null ? "" : String.valueOf(body.getOrDefault("decision", "")).trim().toLowerCase();
        var status = switch (decision) {
            case "approve", "approved" -> io.github.paopaonb666.agentbase.core.approval.ApprovalStatus.APPROVED;
            case "reject", "rejected" -> io.github.paopaonb666.agentbase.core.approval.ApprovalStatus.REJECTED;
            default -> throw new HttpError(422, ErrorCode.VALIDATION, "decision 必须是 approve|reject");
        };
        io.github.paopaonb666.agentbase.core.approval.ApprovalRequest decided;
        try {
            decided = service.decide(req.id(), identity, status,
                    body == null ? "" : String.valueOf(body.getOrDefault("comment", "")));
        } catch (SecurityException e) {
            throw new HttpError(404, ErrorCode.NOT_FOUND, "审批不存在");
        } catch (IllegalStateException e) {
            throw new HttpError(409, ErrorCode.RUN_CONFLICT, e.getMessage());
        }
        io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime.current().audit().record(
                identity.tenantId(), identity.userId(), "approval.decide", "approval", req.id(),
                "{\"decision\":\"" + decided.status().name() + "\",\"run_id\":\"" + runId + "\"}");
        if (decided.status() == io.github.paopaonb666.agentbase.core.approval.ApprovalStatus.EXPIRED) {
            throw new HttpError(409, ErrorCode.RUN_CONFLICT, "审批已过期");
        }
        return Map.of("approval", decided);
    }

    private io.github.paopaonb666.agentbase.core.debug.ReplayService replayService() {
        var audit = io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime.current().audit();
        var runService = runtime.runStore() == null ? null
                : new io.github.paopaonb666.agentbase.core.run.RunService(runtime.runStore(), runtime.settings());
        return new io.github.paopaonb666.agentbase.core.debug.ReplayService(audit,
                new io.github.paopaonb666.agentbase.core.debug.ReplayService.DataSource() {
                    @Override public Object run(String runId) {
                        var store = runtime.runStore();
                        return store == null ? null : store.findRun(runId).orElse(null);
                    }
                    @Override public Object input(String runId) {
                        var store = runtime.runStore();
                        return store == null ? null : store.findRunInput(runId).orElse(null);
                    }
                    @Override public List<?> events(String runId) {
                        var store = runtime.runStore();
                        return store == null ? List.of() : store.listEvents(runId, 0, 1000);
                    }
                    @Override public List<?> usage(String runId) {
                        var store = runtime.runStore();
                        return store == null ? List.of() : store.listUsageByRun(runId);
                    }
                    @Override public List<Map<String, Object>> toolCalls(String runId) {
                        var recorder = runtime.toolRecorder();
                        return recorder == null ? List.of() : recorder.listForRun(runId, 1000, 0);
                    }
                    @Override public List<?> approvals(String runId) {
                        return io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime.current()
                                .approvals().listByRun(runId);
                    }
                }, runService);
    }

    private io.github.paopaonb666.agentbase.core.run.RunRecord ownedRunForReplay(
            String runId, io.github.paopaonb666.agentbase.core.security.Identity identity) {
        var store = runtime.runStore();
        if (store == null) {
            throw new HttpError(503, ErrorCode.MODULE_UNAVAILABLE, "run store 未启用");
        }
        var run = store.findRun(runId)
                .orElseThrow(() -> new HttpError(404, ErrorCode.NOT_FOUND, "run 不存在：" + runId));
        if (!identity.tenantId().equals(run.tenantId())
                || !identity.userId().equals(run.userId())) {
            throw new HttpError(404, ErrorCode.NOT_FOUND, "run 不存在：" + runId);
        }
        return run;
    }

    @GetMapping(value = "/v1/runs/{run_id}/replay", produces = "application/json")
    public Map<String, Object> replayRun(
            @org.springframework.web.bind.annotation.PathVariable("run_id") String runId,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader) {
        var identity = requirePermission(userIdHeader, sigHeader, tsHeader, nonceHeader,
                io.github.paopaonb666.agentbase.core.security.Permission.RUN_READ);
        ownedRunForReplay(runId, identity);
        var bundle = replayService().bundle(identity.tenantId(), runId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("run_id", bundle.runId());
        out.put("tenant_id", bundle.tenantId());
        out.put("run", bundle.run());
        out.put("input", bundle.input());
        out.put("events", bundle.events());
        out.put("usage", bundle.usage());
        out.put("tool_calls", bundle.toolCalls());
        out.put("approvals", bundle.approvals());
        out.put("audit_events", bundle.auditEvents());
        out.put("diagnostics", bundle.diagnostics());
        out.put("recorded_fork_supported", bundle.recordedForkSupported());
        return out;
    }

    @GetMapping(value = "/v1/runs/{run_id}/replay/events", produces = "text/event-stream")
    public org.springframework.web.servlet.mvc.method.annotation.SseEmitter replayEvents(
            @org.springframework.web.bind.annotation.PathVariable("run_id") String runId,
            @org.springframework.web.bind.annotation.RequestParam(value = "after_seq", required = false) String afterSeqRaw,
            @org.springframework.web.bind.annotation.RequestParam(value = "speed", required = false) String speedRaw,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader) {
        var identity = requirePermission(userIdHeader, sigHeader, tsHeader, nonceHeader,
                io.github.paopaonb666.agentbase.core.security.Permission.RUN_READ);
        ownedRunForReplay(runId, identity);
        long afterSeq = 0L;
        if (afterSeqRaw != null && !afterSeqRaw.isBlank()) {
            try {
                afterSeq = Long.parseLong(afterSeqRaw.trim());
            } catch (NumberFormatException e) {
                throw new HttpError(400, ErrorCode.BAD_REQUEST, "invalid_after_seq");
            }
        }
        double speed = 1.0;
        if (speedRaw != null && !speedRaw.isBlank()) {
            try {
                speed = Double.parseDouble(speedRaw.trim());
            } catch (NumberFormatException e) {
                speed = 1.0;
            }
        }
        var emitter = new org.springframework.web.servlet.mvc.method.annotation.SseEmitter(0L);
        var store = runtime.runStore();
        if (store == null) {
            emitter.completeWithError(new HttpError(503, ErrorCode.MODULE_UNAVAILABLE, "run store 未启用"));
            return emitter;
        }
        try {
            for (var event : store.listEvents(runId, afterSeq, 1000)) {
                emitter.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter.event()
                        .id(String.valueOf(event.seq()))
                        .name(event.eventType())
                        .data(event.eventJson()));
            }
            emitter.complete();
        } catch (Exception e) {
            emitter.completeWithError(e);
        }
        return emitter;
    }

    @GetMapping(value = "/v1/runs/{run_id}/diagnostics", produces = "application/json")
    public Map<String, Object> replayDiagnostics(
            @org.springframework.web.bind.annotation.PathVariable("run_id") String runId,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader) {
        var identity = requirePermission(userIdHeader, sigHeader, tsHeader, nonceHeader,
                io.github.paopaonb666.agentbase.core.security.Permission.RUN_READ);
        ownedRunForReplay(runId, identity);
        return replayService().diagnostics(identity.tenantId(), runId);
    }

    @org.springframework.web.bind.annotation.PostMapping(value = "/v1/runs/{run_id}/fork", produces = "application/json")
    public Map<String, Object> forkRun(
            @org.springframework.web.bind.annotation.PathVariable("run_id") String runId,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader,
            @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body) {
        var identity = requirePermission(userIdHeader, sigHeader, tsHeader, nonceHeader,
                io.github.paopaonb666.agentbase.core.security.Permission.RUN_CREATE);
        var original = ownedRunForReplay(runId, identity);
        String mode = body == null || body.get("mode") == null
                ? "recorded" : String.valueOf(body.get("mode")).trim().toLowerCase();
        String newRunId = io.github.paopaonb666.agentbase.core.run.RunIds.newRunId();
        if ("recorded".equals(mode)) {
            Map<String, Object> recorded = replayService().forkRecorded(identity.tenantId(), runId, newRunId);
            if (runDispatcher != null && recorded.get("run_id") instanceof String createdRunId) {
                runDispatcher.submit(createdRunId);
            }
            return recorded;
        }
        if (!"live".equals(mode)) {
            throw new HttpError(422, ErrorCode.VALIDATION, "mode 必须是 recorded|live");
        }
        var store = runtime.runStore();
        if (store == null) {
            throw new HttpError(503, ErrorCode.MODULE_UNAVAILABLE, "run store 未启用");
        }
        var originalInput = store.findRunInput(runId).orElse(null);
        String message = body.get("message") == null
                ? (originalInput == null ? "" : originalInput.message())
                : String.valueOf(body.get("message"));
        String forkThread = io.github.paopaonb666.agentbase.core.run.RunIds
                .forkThreadId(original.module(), newRunId);
        var request = new io.github.paopaonb666.agentbase.core.run.NewRunRequest(
                newRunId, original.userId(), original.module(), original.graphModule(), forkThread,
                io.github.paopaonb666.agentbase.core.run.RunKind.INVOKE, original.mode(),
                original.profile(), null, identity.tenantId(), original.runId(), original.runId(),
                original.agentId());
        var input = originalInput == null
                ? new io.github.paopaonb666.agentbase.core.run.RunInput(
                        newRunId, message, List.of(), null, false)
                : new io.github.paopaonb666.agentbase.core.run.RunInput(
                        newRunId, message, originalInput.attachments(),
                        originalInput.parentNodeId(), originalInput.regenerate());
        var service = new io.github.paopaonb666.agentbase.core.run.RunService(store, runtime.settings());
        var created = service.createRun(request, input);
        if (runDispatcher != null) {
            runDispatcher.submit(created.runId());
        }
        io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime.current().audit().record(
                identity.tenantId(), identity.userId(), "replay.fork", "run", newRunId,
                "{\"forked_from\":\"" + runId + "\",\"mode\":\"live\"}");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("run_id", created.runId());
        out.put("forked_from", runId);
        out.put("mode", "live");
        out.put("tenant_id", identity.tenantId());
        out.put("status", created.status().wire());
        out.put("side_effects", "live-run-created");
        return out;
    }

    @org.springframework.web.bind.annotation.PutMapping(value = "/v1/budgets", produces = "application/json")
    public Map<String, Object> setBudget(
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader,
            @org.springframework.web.bind.annotation.RequestBody Map<String, Object> body) {
        var identity = requirePermission(userIdHeader, sigHeader, tsHeader, nonceHeader,
                io.github.paopaonb666.agentbase.core.security.Permission.BUDGET_ADMIN);
        Object raw = body == null ? null : body.get("limit_usd");
        if (raw == null) {
            throw new HttpError(422, ErrorCode.VALIDATION, "limit_usd 必填");
        }
        double usd;
        try {
            usd = Double.parseDouble(String.valueOf(raw));
        } catch (NumberFormatException e) {
            throw new HttpError(422, ErrorCode.VALIDATION, "limit_usd 必须是数字");
        }
        if (usd < 0) {
            throw new HttpError(422, ErrorCode.VALIDATION, "limit_usd 必须 >= 0");
        }
        long micros = Math.round(usd * 1_000_000);
        io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime.current()
                .budget().setLimit(identity, micros);
        io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime.current().audit().record(
                identity.tenantId(), identity.userId(), "budget.update", "budget",
                identity.userId(), "{\"limit_micros\":" + micros + "}");
        return Map.of("tenant_id", identity.tenantId(), "user_id", identity.userId(),
                "limit_micros", micros);
    }

    @GetMapping(value = "/metrics", produces = "text/plain; version=0.0.4; charset=utf-8")
    public ResponseEntity<String> metrics(
            @org.springframework.web.bind.annotation.RequestHeader(value = "Authorization", required = false)
            String authorization) {
        String token = runtime == null ? "" : runtime.settings().observability.metricsToken.value().strip();
        if (!token.isEmpty()) {
            String expected = "Bearer " + token;
            if (authorization == null || !java.security.MessageDigest.isEqual(
                    authorization.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    expected.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
                throw new HttpError(401, ErrorCode.UNAUTHORIZED, "metrics 需要 Bearer 令牌");
            }
        }
        return metrics();
    }

    /** 无参形态（测试直调/内部复用）：不校验 metrics token。 */
    public ResponseEntity<String> metrics() {
        String body = Metrics.http().render()
                + Metrics.tool().renderToolMetrics()
                + Metrics.memory().renderMemoryMetrics()
                + Metrics.llm().renderLlmMetrics()
                + io.github.paopaonb666.agentbase.core.llm.CircuitBreakedModelRuntime.renderMetrics()
                + Metrics.events().renderEventDropMetrics()
                + Metrics.context().renderContextMetrics()
                + Metrics.renderEmbeddingCooldownMetrics()
                + Metrics.server().render()
                + Metrics.redis().render()
                + Metrics.cache().render()
                + Metrics.locks().render()
                + io.github.paopaonb666.agentbase.core.storage.MySqlPools.renderMetrics()
                + io.github.paopaonb666.agentbase.core.run.RunHealth.renderMetrics();
        if (runtime != null && runtime.usageRecorder() != null) {
            body += runtime.usageRecorder().renderMetrics();
        }
        if (runtime != null && runtime.logQueue() != null) {
            runtime.logQueue().refreshDepth();
            body += runtime.logQueue().renderMetrics(false);
        }
        if (runtime != null && runtime.taskQueue() != null) {
            try {
                runtime.taskQueue().refreshDepths();
            } catch (RuntimeException ignored) {
                // 深度查询失败不阻塞 /metrics；health 已报 error。
            }
            body += runtime.taskQueue().renderMetrics();
        }
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(
                "text/plain; version=0.0.4; charset=utf-8")).body(body);
    }
}
