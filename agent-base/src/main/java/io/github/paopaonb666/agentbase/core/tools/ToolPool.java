package io.github.paopaonb666.agentbase.core.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import io.github.paopaonb666.agentbase.core.ThreadId;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.NodeContext;
import io.github.paopaonb666.agentbase.core.graph.RunConfig;
import io.github.paopaonb666.agentbase.extensions.Metrics;
import io.github.paopaonb666.agentbase.extensions.Observability;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import io.github.paopaonb666.agentbase.extensions.toollog.ToolCallRecord;
import io.github.paopaonb666.agentbase.extensions.toollog.ToolCallRecorder;

/**
 * 共享工具池（阶段 3）。
 *
 * <p>每个模块通过 {@code AgentModule.getTools()} 贡献工具；每个运行时
 * 装配一次池，再通过 {@code ModuleContext.tools} 交还给模块。工具失败
 * 会被归一成模型可读的文本反馈（模型看到错误并能恢复——工具异常绝不
 * 会让图崩溃）。
 *
 * <p>每个工具都用挂钟超时（TOOL_TIMEOUT_SECONDS）包装：截止时间在调用
 * 方一侧得到遵守，超时后调用方立即收到超时文本；失控工具留在后台线程
 * 跑完直至自然结束（有界泄漏，已记录在案的权衡）——超时即
 * {@code cancel(true)}，被取消任务的工具体结束时计入
 * {@link #leakedTaskCount()}（累计口径，不回零）。执行线程池有界
 * （#25，此前是全仓唯一的 {@code newCachedThreadPool} 无界池）：
 * 常驻 8 / 峰值 64 / 队列 200 / AbortPolicy，容量远超现实负载
 * （AGENT_MAIN_CONCURRENCY 默认 8），只防 OOM 级失控；池满被拒的提交
 * 归一成模型可读文本（"tool execution failed: pool saturated"，
 * LOG.warn，metrics 走 outcome=error 既有通道），池水位见
 * {@link #activeThreadCount()} / {@link #queuedCount()}（暂不接
 * /metrics，由指标收口任务统一接线）。包装层同时是
 * <b>工具调用可观测的唯一收口</b>（M5）：执行前后发 {@code tool_call}
 * 流事件，完结时把记录交给 recorder 落库——成功、超时、异常、参数校验
 * 失败（outcome=invalid，#334/#335：不执行、回喂契约文本）四种结局
 * 都会被记录。
 *
     * <p>对应 Python 侧 {@code core/tools.py}。
     *
     * <p>#16 工具表稳定排序：{@link #specifications()} /
     * {@link #registeredTools()} 按工具名字典序返回——装配序会随模块清单
     * 漂移，排序保证 prompt 工具表前缀逐字节稳定（KV-cache 友好）。Python
     * 侧 {@code build_tool_pool} 仍按装配序返回（不排序），Java 侧排序属
     * 单边增强（差异表 #315 后续补行）。
     */
public final class ToolPool {

    private static final Logger LOG = LoggerFactory.getLogger(ToolPool.class);

    /** 默认挂钟预算（对应 DEFAULT_TOOL_TIMEOUT_SECONDS）。 */
    public static final double DEFAULT_TOOL_TIMEOUT_SECONDS = 30.0;

    /** 无法装配工具池（工具名重复）时抛出。 */
    public static final class ToolPoolError extends IllegalArgumentException {
        public ToolPoolError(String message) { super(message); }
    }

    /** 某个工具超出了其挂钟预算而被截断。 */
    public static final class ToolTimeoutError extends RuntimeException {
        public ToolTimeoutError(String message) { super(message); }
    }

    // 工具错误文本会进入 ToolMessage（模型 + 会话历史回放都会看到）：
    // URL 脱敏、长度封顶，避免把内部端点/巨型负载泄给前端。
    private static final java.util.regex.Pattern TOOL_ERROR_URL_RE =
            java.util.regex.Pattern.compile("[a-zA-Z][a-zA-Z0-9+.\\-]*://\\S+");
    private static final int TOOL_ERROR_MAX_CHARS = 300;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    // #25 有界池参数：容量远超现实负载（AGENT_MAIN_CONCURRENCY 默认 8，
    // callAll 并发槽复用同一池），只防 OOM 级失控——队列满且线程到峰值
    // 后才拒绝（AbortPolicy），拒绝由 call/callAll 捕获并归一。
    private static final int POOL_CORE_SIZE = 8;
    private static final int POOL_MAX_SIZE = 64;
    private static final long POOL_KEEP_ALIVE_SECONDS = 60L;
    private static final int POOL_QUEUE_CAPACITY = 200;

    /** 工具执行用的有界守护线程池（对应 Python 的 daemon 线程语义；#25 前为 newCachedThreadPool）。 */
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(
            POOL_CORE_SIZE, POOL_MAX_SIZE, POOL_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(POOL_QUEUE_CAPACITY),
            r -> {
                Thread t = new Thread(r, "agent-tool-worker");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.AbortPolicy());

    /** 超时被 cancel(true) 的任务在其工具体结束时的累计计数（#25 泄漏口径，不回零）。 */
    private final AtomicLong leakedTasks = new AtomicLong();

    private final Map<String, Entry> tools;
    private final ToolCallRecorder recorder;
    private final ToolResilience resilience;
    // 条目 6 / 汇总 5 顺修：MCP 工具名的装配期名单——MCP 工具实际命名是
    // "{server}_{tool}"（非 mcp_ 前缀），不可信标记/外置判据需要显式归属
    // 而非前缀猜测。判据消费在 ContextEngine.isExternalDataTool(name, isMcpTool)。
    private final java.util.Set<String> mcpToolNames;

    private record Entry(AgentTool inner, ToolSpecification spec, double timeout) {}

    private ToolPool(Map<String, Entry> tools, ToolCallRecorder recorder,
                     java.util.Set<String> mcpToolNames, ToolResilience resilience) {
        this.tools = tools;
        this.recorder = recorder;
        this.mcpToolNames = mcpToolNames;
        this.resilience = resilience;
    }

    /**
     * 把模块工具与工具库工具收集进一个带超时包装、无冲突的池。
     * 重复的工具名会中止启动——两个同名工具会让工具调用路由变得模糊，
     * 这是一个快速失败的配置错误；该检查覆盖模块工具与工具库工具的整体。
     */
    public static ToolPool build(List<AgentTool> moduleTools, List<AgentTool> extraTools,
                                 double defaultTimeout, Map<String, Double> timeouts,
                                 ToolCallRecorder recorder) {
        return build(moduleTools, extraTools, defaultTimeout, timeouts, recorder, null);
    }

    /** 带工具韧性配置（重试/黑名单/全局失败预算）的生产装配入口。 */
    public static ToolPool build(List<AgentTool> moduleTools, List<AgentTool> extraTools,
                                 double defaultTimeout, Map<String, Double> timeouts,
                                 ToolCallRecorder recorder, Settings.ToolkitSettings toolkit) {
        ToolResilience resilience = toolkit == null ? null : new ToolResilience(
                toolkit.retryEnabled, toolkit.retryMaxAttempts,
                toolkit.retryBackoffBaseSeconds, toolkit.retryBackoffCapSeconds,
                toolkit.retryOnTimeout, toolkit.blacklistThreshold,
                toolkit.blacklistCooldownSeconds, toolkit.blacklistMaxCooldownSeconds,
                toolkit.globalFailureBudget, toolkit.globalFailureWindowSeconds);
        Map<String, Entry> pool = new LinkedHashMap<>();
        java.util.Set<String> mcpNames = new java.util.LinkedHashSet<>();
        for (AgentTool tool : moduleTools) {
            put(pool, tool, "module", defaultTimeout, timeouts);
        }
        for (AgentTool tool : extraTools) {
            put(pool, tool, "toolkit", defaultTimeout, timeouts);
        }
        // 条目 6：装配期收集 MCP 工具名（McpTool 适配器实例；判据消费在
        // ContextEngine.isExternalDataTool(name, isMcpTool)，Graphs/ExecuteNode
        // 两个接线点经 nodeCtx.tools().isMcpTool(name) 传入）。
        for (Entry entry : pool.values()) {
            if (entry.inner() instanceof io.github.paopaonb666.agentbase.toolkit.mcp.McpTool) {
                mcpNames.add(entry.inner().name());
            }
        }
        // #33：装配期把工具名闭集显式交给指标层（基数防漂移；未注册名照常计数并 WARN 一次）。
        Metrics.tool().registerNames(pool.keySet());
        return new ToolPool(Map.copyOf(pool), recorder, java.util.Set.copyOf(mcpNames), resilience);
    }

    private static void put(Map<String, Entry> pool, AgentTool tool, String sourceKind,
                            double defaultTimeout, Map<String, Double> timeouts) {
        if (pool.containsKey(tool.name())) {
            throw new ToolPoolError(
                    "duplicate tool name '%s' contributed by %s; tool names must be unique "
                            .formatted(tool.name(), sourceKind)
                            + "across modules and toolkit");
        }
        pool.put(tool.name(), new Entry(tool, tool.specification(),
                timeouts.getOrDefault(tool.name(), defaultTimeout)));
    }

    /**
     * 池内全部工具的 ToolSpecification（按名字稳定排序，#16），供绑定模型。
     *
     * <p>#16：装配序会随模块清单漂移（且 Map.copyOf 本身不保序），模型看到
     * 的工具表顺序漂移会破坏 prompt 前缀稳定性（KV-cache 命中率）。排序在
     * 返回时按工具名字典序做（内部存储不动），保证工具表前缀逐字节稳定。
     */
    public List<ToolSpecification> specifications() {
        return sortedEntries().stream().map(entry -> entry.getValue().spec()).toList();
    }

    /** 池内登记的原始工具视图（按名字稳定排序，同 {@link #specifications()}；ModuleContext 交给模块用）。 */
    public List<AgentTool> registeredTools() {
        return sortedEntries().stream().map(entry -> entry.getValue().inner()).toList();
    }

    /** #16：池内条目按工具名字典序（键即工具名）；排序在返回时做，内部存储保持装配态。 */
    private List<Map.Entry<String, Entry>> sortedEntries() {
        return tools.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .toList();
    }

    /** 池是否为空。 */
    public boolean isEmpty() {
        return tools.isEmpty();
    }

    /**
     * 该名字是否是池内登记的 MCP 工具（条目 6）：名单在装配期从 McpTool
     * 实例收集。池未接（NodeContext.tools() 为 null）由调用方短路为 false；
     * 空池/未登记名一律 false——判据只认装配期名单，不做前缀猜测
     * （MCP 工具命名是 "{server}_{tool}"，与 "mcp_" 前缀判据脱节，见
     * ContextEngine.isExternalDataTool 2 参重载）。
     */
    public boolean isMcpTool(String name) {
        return name != null && mcpToolNames.contains(name);
    }

    /**
     * 执行工具并返回结果文本（对应 ToolNode + _TimeoutTool._arun）。
     * 任何失败都被归一成模型可读文本，绝不上抛。
     */
    public String call(String name, String argsJson, RunConfig config, NodeContext ctx) {
        Entry entry = tools.get(name);
        if (entry == null) {
            return handleToolError(new IllegalArgumentException("unknown tool '%s'".formatted(name)));
        }
        String callId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Map<String, Object> safeArgs = jsonSafe(argsJson);
        emitToolCall(ctx, callId, name, "start", safeArgs, null, null, null, null);
        long started = System.nanoTime();
        String outcome = "ok";
        String resultText = "";
        String errorText = "";
        Future<String> future = null;
        io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime gov =
                io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime.current();
        io.github.paopaonb666.agentbase.core.security.Identity identity =
                io.github.paopaonb666.agentbase.core.security.TenantContext.current();
        if (config != null && config.userId() != null && !config.userId().isBlank()
                && "default".equals(identity.userId())) {
            identity = new io.github.paopaonb666.agentbase.core.security.Identity(
                    identity.tenantId(), config.userId(), identity.roles(), identity.scopes(), identity.authMode());
        }
        String runId = ctx != null && ctx.runContext() != null ? ctx.runContext().runId()
                        : (io.github.paopaonb666.agentbase.core.llm.UsageContext.current() == null ? ""
                        : io.github.paopaonb666.agentbase.core.llm.UsageContext.current().runId());
        try {
            if (!io.github.paopaonb666.agentbase.core.collab.SubAgentContext.toolAllowed(name)) {
                outcome = "subagent_denied";
                errorText = "tool '" + name + "' not allowed in sub-agent scope";
                return errorText;
            }
            io.github.paopaonb666.agentbase.core.policy.PolicyDecision policyDecision =
                    gov.policy().evaluate(identity, name, argsJson, entry.inner().risk());
            if (policyDecision.action() == io.github.paopaonb666.agentbase.core.policy.PolicyDecision.Action.DENY) {
                outcome = "policy_denied";
                errorText = "tool '" + name + "' denied by policy: " + policyDecision.reason();
                return errorText;
            }
            if (policyDecision.action() == io.github.paopaonb666.agentbase.core.policy.PolicyDecision.Action.REQUIRE_APPROVAL
                    && gov.approvals().findApprovedByTool(runId, name).isEmpty()) {
                outcome = "approval_required";
                errorText = "tool '" + name + "' requires approval: " + policyDecision.reason();
                return errorText;
            }
            if (entry.inner().requiresSandbox() && !gov.sandbox().isolating()) {
                outcome = "sandbox_unavailable";
                errorText = "sandbox unavailable: tool '" + name
                        + "' 需要 SANDBOX_PROVIDER=process|docker";
                return errorText;
            }
            if (!gov.abuseGuard().allow(runId, name)) {
                outcome = "abuse_blocked";
                errorText = "tool '" + name + "' blocked: 调用次数超过 TOOL_MAX_CALLS_* 限制";
                return errorText;
            }
            // #334/#335：执行前对声明的参数面做轻校验，失败短路（不进工具
            // 线程），回喂结构化错误让模型一轮自愈。契约见
            // ToolArgsValidator.contractText，由 ToolPoolValidationTest 锁定。
            String effectiveArgs = argsJson;
            java.util.List<String> validationErrors = validateArgs(entry.spec(), effectiveArgs);
            if (!validationErrors.isEmpty()) {
                java.util.Optional<String> repaired = ArgRepairer.repair(effectiveArgs);
                if (repaired.isPresent() && validateArgs(entry.spec(), repaired.get()).isEmpty()) {
                    effectiveArgs = repaired.get();
                    validationErrors = java.util.List.of();
                }
            }
            if (!validationErrors.isEmpty()) {
                outcome = "invalid";
                errorText = io.github.paopaonb666.agentbase.toolkit.ToolArgsValidator
                        .contractText(validationErrors);
                return errorText;
            }
            final String callArgs = effectiveArgs;
            if (resilience != null) {
                if (resilience.blacklisted(name)) {
                    outcome = "blacklisted";
                    errorText = "tool '" + name + "' temporarily blacklisted after repeated failures";
                    return errorText;
                }
                if (resilience.globalBudgetExceeded()) {
                    outcome = "global_failure_budget";
                    errorText = "tool '" + name + "' blocked: global failure budget exhausted";
                    return errorText;
                }
            }
            // #162：MDC（request id + MemoryScope 的 user/thread）随任务
            // 进工具线程——工具体内的日志与作用域读取和调用方一致（此前
            // 工具线程 MDC 全空，记忆工具经池调用会落到 default 用户作用域）。
            // #25 泄漏计数：超时路径先置 per-call 标志再 cancel(true)；
            // 被取消任务的工具体结束时（finally）发现标志 → 计一次泄漏。
            AtomicBoolean cancelledByTimeout = new AtomicBoolean(false);
            io.github.paopaonb666.agentbase.core.run.LeaseGuard guard =
                    ctx != null ? ctx.leaseGuard() : null;
            io.github.paopaonb666.agentbase.core.llm.UsageContext.Attribution usageAttr =
                    io.github.paopaonb666.agentbase.core.llm.UsageContext.current();
            try {
                future = executor.submit(Observability.wrapCallable(() -> {
                    io.github.paopaonb666.agentbase.core.llm.UsageContext.Attribution prevUsage =
                            io.github.paopaonb666.agentbase.core.llm.UsageContext.bind(usageAttr);
                    try {
                        if (guard != null) {
                            guard.assertHeld();
                        }
                        return invokeWithResilience(entry, callArgs, new AgentTool.ToolContext(config, ctx));
                    } finally {
                        io.github.paopaonb666.agentbase.core.llm.UsageContext.restore(prevUsage);
                        if (cancelledByTimeout.get()) {
                            leakedTasks.incrementAndGet();
                        }
                    }
                }));
            } catch (RejectedExecutionException e) {
                // #25：有界池饱和。照 unknown tool/timeout 的归一风格回喂
                // 模型可读文本；metrics 经 finally track() 走 outcome=error
                // 既有通道。绝不抛错打断对话。
                LOG.warn("tool {}: 线程池饱和，任务提交被拒（有界池队列 {}）",
                        name, POOL_QUEUE_CAPACITY, e);
                outcome = "error";
                errorText = handleToolError(new RejectedExecutionException("pool saturated"));
                return errorText;
            }
            try {
                resultText = future.get((long) (entry.timeout() * 1000), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                cancelledByTimeout.set(true); // 先登记泄漏标志，再取消
                future.cancel(true);
                outcome = "timeout";
                errorText = "tool '%s' exceeded %ss timeout".formatted(name, entry.timeout());
                // 与 Python 侧一致：超时异常经 ToolNode 的 handle_tool_error
                // 归一后作为 ToolMessage 反馈给模型（带统一前缀）。
                throw new ToolTimeoutError(errorText);
            } catch (java.util.concurrent.ExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                // X1：工具内嵌套 interrupt（审批暂停）必须透传，不能被
                // 归一成错误 ToolMessage 吞掉。
                if (cause instanceof io.github.paopaonb666.agentbase.core.graph.PauseForApprovalException pause) {
                    throw pause;
                }
                if (cause instanceof io.github.paopaonb666.agentbase.core.run.RunLeaseLostException leaseLost) {
                    throw leaseLost;
                }
                outcome = "error";
                errorText = handleToolError(asException(cause));
                return errorText; // 归一文本直接作为工具结果反馈给模型
            }
            resultText = gov.abuseGuard().capResult(resultText);
            return resultText;
        } catch (ToolTimeoutError e) {
            return handleToolError(e); // 超时异常同样经 ToolNode 归一语义反馈给模型
        } catch (InterruptedException e) {
            // R3-1：调用方取消（callAll 取消并发兄弟）时同步中断工具线程，
            // 避免孤儿任务继续跑。
            if (future != null) {
                future.cancel(true);
            }
            Thread.currentThread().interrupt();
            outcome = "error";
            errorText = "tool execution failed: interrupted";
            return errorText;
        } finally {
            long durationMs = (System.nanoTime() - started) / 1_000_000;
            track(ctx, callId, name, safeArgs, started, outcome, resultText, errorText, durationMs);
        }
    }

    /** 经工具韧性层执行（null = 直通，保留测试/兜底池的旧行为）。 */
    private String invokeWithResilience(Entry entry, String callArgs, AgentTool.ToolContext toolCtx)
            throws Exception {
        if (resilience == null) {
            return entry.inner().call(callArgs, toolCtx);
        }
        try {
            return resilience.execute(entry.inner().name(), entry.inner().idempotent(), () -> {
                try {
                    return entry.inner().call(callArgs, toolCtx);
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new ToolCallFailure(e);
                }
            });
        } catch (ToolCallFailure e) {
            if (e.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw e;
        }
    }

    private static final class ToolCallFailure extends RuntimeException {
        ToolCallFailure(Throwable cause) {
            super(cause);
        }
    }

    /** 执行前校验：解析失败按一条结构化错误处理（空参视作 {}）。 */
    private static java.util.List<String> validateArgs(ToolSpecification spec, String argsJson) {
        com.fasterxml.jackson.databind.JsonNode parsed;
        try {
            parsed = MAPPER.readTree(argsJson == null || argsJson.strip().isEmpty()
                    ? "{}" : argsJson);
        } catch (Exception e) {
            return java.util.List.of("参数必须是合法 JSON 对象（解析失败：" + e.getMessage() + "）");
        }
        return io.github.paopaonb666.agentbase.toolkit.ToolArgsValidator
                .validate(spec.parameters(), parsed);
    }

    /**
     * 批量执行一轮 tool_calls（#337）：池内只读工具（{@link AgentTool#readOnly()}）
     * 并发跑（tool_call 事件按 call_id 自配对，乱序完成安全），有副作用的
     * 串行；结果严格按请求顺序返回。
     *
     * <p>{@code runner} 是单请求执行通道：普通图节点传 {@code (req) ->
     * this.call(req.name(), req.arguments(), config, ctx)}；supervisor 的
     * handoff 传 {@code runHandoff}（handoff 工具不在池内 → 按非只读串行，
     * 语义与原实现一致）。串行槽的异常原样传播（handoff 依赖这一语义）；
     * 并发槽由池通道保证不抛（pool.call 全归一）。
     */
    public List<String> callAll(List<dev.langchain4j.agent.tool.ToolExecutionRequest> requests,
                                RunConfig config, NodeContext ctx,
                                java.util.function.Function<dev.langchain4j.agent.tool.ToolExecutionRequest, String> runner) {
        int size = requests.size();
        if (size <= 1) {
            return requests.stream().map(runner).toList();
        }
        // 槽位：String = 已完成的串行结果（异常在提交时原样抛出）；
        // Future<String> = 并发中的只读任务。
        List<Object> slots = new java.util.ArrayList<>(size);
        List<java.util.concurrent.Future<String>> concurrent = new java.util.ArrayList<>();
        try {
            for (dev.langchain4j.agent.tool.ToolExecutionRequest request : requests) {
                Entry entry = tools.get(request.name() == null ? "" : request.name());
                if (entry != null && entry.inner().readOnly()) {
                    // #162：并发槽同样转发 MDC（wrapSupplier 在调用方线程捕获快照）。
                    try {
                        io.github.paopaonb666.agentbase.core.llm.UsageContext.Attribution usageAttr =
                                io.github.paopaonb666.agentbase.core.llm.UsageContext.current();
                        java.util.function.Supplier<String> wrapped =
                                Observability.wrapSupplier(() ->
                                        io.github.paopaonb666.agentbase.core.llm.UsageContext.with(
                                                usageAttr, () -> runner.apply(request)));
                        java.util.concurrent.Future<String> future = executor.submit(wrapped::get);
                        concurrent.add(future);
                        slots.add(future);
                    } catch (RejectedExecutionException e) {
                        // #25：并发槽提交被拒——归一文本占位该槽结果（并发槽
                        // 契约：由池通道保证不抛；pool.call 侧同款归一）。
                        LOG.warn("tool {}: 线程池饱和，并发槽提交被拒", request.name(), e);
                        slots.add(handleToolError(new RejectedExecutionException("pool saturated")));
                    }
                } else {
                    slots.add(runner.apply(request)); // 异常原样传播（语义同旧 for 循环）
                }
            }
        } catch (RuntimeException e) {
            // R3-1：串行槽异常（含嵌套审批暂停）时取消已提交的并发兄弟。
            cancelAll(concurrent);
            throw e;
        }
        List<String> out = new java.util.ArrayList<>(size);
        for (Object slot : slots) {
            if (slot instanceof String text) {
                out.add(text);
                continue;
            }
            try {
                out.add(((java.util.concurrent.Future<String>) slot).get());
            } catch (java.util.concurrent.ExecutionException e) {
                // R3-1：任一并发槽失败（含嵌套审批暂停）先取消兄弟再上抛。
                cancelAll(concurrent);
                Throwable cause = e.getCause() == null ? e : e.getCause();
                if (cause instanceof io.github.paopaonb666.agentbase.core.graph.PauseForApprovalException pause) {
                    throw pause;
                }
                if (cause instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw new java.util.concurrent.CompletionException(cause);
            } catch (InterruptedException e) {
                cancelAll(concurrent);
                Thread.currentThread().interrupt();
                throw new IllegalStateException("tool batch interrupted", e);
            } catch (java.util.concurrent.CancellationException e) {
                cancelAll(concurrent);
                throw e;
            }
        }
        return out;
    }

    private static void cancelAll(List<java.util.concurrent.Future<String>> futures) {
        for (java.util.concurrent.Future<String> future : futures) {
            if (!future.isDone()) {
                future.cancel(true);
            }
        }
    }

    private static Exception asException(Throwable t) {
        return t instanceof Exception e ? e : new IllegalStateException(t.getMessage(), t);
    }

    /** 超时被 cancel(true) 的任务在工具体结束时的累计泄漏计数（#25；不回零）。 */
    public long leakedTaskCount() {
        return leakedTasks.get();
    }

    /** 池水位：正在执行工具的线程数（#25；暂不接 /metrics，由指标收口任务统一接线）。 */
    public int activeThreadCount() {
        return executor.getActiveCount();
    }

    /** 池水位：排队等待执行的任务数（#25；暂不接 /metrics）。 */
    public int queuedCount() {
        return executor.getQueue().size();
    }

    /** 完结一支调用：发流事件 + 交审计记录（两者都绝不抛错打断对话）。 */
    private void track(NodeContext ctx, String callId, String name, Map<String, Object> safeArgs,
                       long startedNanos, String outcome, String resultText, String errorText,
                       long durationMs) {
        try {
            emitToolCall(ctx, callId, name, "end", safeArgs, resultText.isEmpty() ? null : resultText,
                    outcome, (int) durationMs, errorText.isEmpty() ? null : errorText);
        } catch (Exception e) {
            LOG.debug("tool {}: emit tool_call end failed", name, e);
        }
        if (recorder != null) {
            try {
                ThreadId parsed = ThreadId.tryParse(ctx != null ? ctx.config().threadId() : "");
                var gov = io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime.current();
                var identity = io.github.paopaonb666.agentbase.core.security.TenantContext.current();
                String runId = ctx != null && ctx.runContext() != null ? ctx.runContext().runId()
                        : (io.github.paopaonb666.agentbase.core.llm.UsageContext.current() == null ? ""
                        : io.github.paopaonb666.agentbase.core.llm.UsageContext.current().runId());
                String policyDecision = "policy_denied".equals(outcome) ? "DENY"
                        : "approval_required".equals(outcome) ? "REQUIRE_APPROVAL" : "ALLOW";
                String approvalId = "approval_required".equals(outcome) ? ""
                        : gov.approvals().findApprovedByTool(runId, name).map(r -> r.id()).orElse("");
                String sandboxId = "sandbox_unavailable".equals(outcome) ? "" : gov.sandbox().id();
                String argsDump = gov.pii().redactJson(jsonDump(safeArgs));
                String redactedResult = gov.pii().redact(resultText);
                String redactedError = gov.pii().redact(errorText);
                recorder.record(new ToolCallRecord(
                        callId,
                        name,
                        outcome,
                        trunc(argsDump, ToolCallRecord.ARGS_MAX_CHARS),
                        trunc(redactedResult, ToolCallRecord.RESULT_MAX_CHARS),
                        trunc(redactedError, ToolCallRecord.ERROR_MAX_CHARS),
                        durationMs,
                        parsed == null ? "" : ctx.config().threadId(),
                        parsed == null ? "" : parsed.module(),
                        Observability.requestId(),
                        System.currentTimeMillis(),
                        identity.tenantId(), runId, policyDecision, approvalId, sandboxId,
                        sha256Hex(argsDump), sha256Hex(redactedResult),
                        resilience == null ? 1 : resilience.lastAttempts(), outcome));
            } catch (Exception e) {
                LOG.error("tool {}: recorder.record failed", name, e);
            }
        }
        Metrics.tool().observeTool(name, outcome, durationMs / 1000.0);
        try {
            var gov = io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime.current();
            var identity = io.github.paopaonb666.agentbase.core.security.TenantContext.current();
            String runId = ctx != null && ctx.runContext() != null ? ctx.runContext().runId()
                        : (io.github.paopaonb666.agentbase.core.llm.UsageContext.current() == null ? ""
                        : io.github.paopaonb666.agentbase.core.llm.UsageContext.current().runId());
            String payload = "{\"run_id\":\"" + runId + "\",\"tool\":\"" + name
                    + "\",\"outcome\":\"" + outcome + "\",\"duration_ms\":" + durationMs + "}";
            gov.audit().record(identity.tenantId(), identity.userId(), "tool.call",
                    "tool", name, payload);
        } catch (Exception ignored) {
        }
    }

    private static void emitToolCall(NodeContext ctx, String callId, String name, String phase,
                                     Map<String, Object> args, String result, String status,
                                     Integer durationMs, String error) {
        if (ctx != null) {
            ctx.emit(new Events.ToolCallEvent(callId, name, phase, args, result, status, durationMs, error));
        }
    }

    /**
     * 把任何工具失败归一成模型可读的反馈：URL 脱敏 + 长度封顶。基座的
     * 契约是"坏掉的工具绝不能打断对话"——每个异常都被转换为模型能够
     * 回应的文本。对应 Python {@code _normalize_tool_error}：str(exc)
     * 对无消息异常是空串（不是 "null"），且 300 字符上限包含前缀整体。
     */
    public static String handleToolError(Exception exc) {
        String raw = exc.getMessage() == null ? "" : exc.getMessage();
        String text = TOOL_ERROR_URL_RE.matcher(raw).replaceAll("<redacted-url>");
        String out = "tool execution failed: " + text;
        return out.length() > TOOL_ERROR_MAX_CHARS ? out.substring(0, TOOL_ERROR_MAX_CHARS) : out;
    }

    /** 把工具参数转成可 JSON 序列化的形式；解析失败降级为 {"_raw": ...}。 */
    private static Map<String, Object> jsonSafe(String argsJson) {
        try {
            Map<String, Object> loaded = MAPPER.readValue(argsJson == null ? "{}" : argsJson,
                    new TypeReference<Map<String, Object>>() {});
            return new TreeMap<>(loaded); // 排序稳定，事件渲染可复现
        } catch (Exception e) {
            Map<String, Object> raw = new LinkedHashMap<>();
            raw.put("_raw", argsJson == null ? "" : argsJson);
            return raw;
        }
    }

    private static String jsonDump(Map<String, Object> value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            return "{\"_raw\": \"unserializable\"}";
        }
    }

    private static String sha256Hex(String text) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(
                    md.digest((text == null ? "" : text).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return "";
        }
    }

    private static String trunc(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max);
    }

    /** 关闭执行线程池（运行时 close 时调用）。 */
    public void close() {
        executor.shutdownNow();
    }
}
