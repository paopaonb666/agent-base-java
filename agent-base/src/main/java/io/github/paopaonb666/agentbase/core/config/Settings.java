package io.github.paopaonb666.agentbase.core.config;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * agent 基座的配置，供运行时消费（按域嵌套的配置节）。
 *
 * <p>本模块是 {@code .env.example} 中声明的配置契约（CONTRACT）的唯一
 * 消费方。设计说明（继承自 Python 侧 config.py）：
 * <ul>
 *   <li>"配置即校验"：每个可能出错的字段都在启动时校验，而不是静默地
 *       使用默认值；校验随配置节就近放置。</li>
 *   <li>不用弱默认密钥；production 环境在没有 {@code LLM_API_KEY} 时
 *       拒绝启动。</li>
 *   <li><b>按域嵌套</b>：{@code LlmSettings} / {@code CheckpointerSettings} /
 *       {@code ToolkitSettings} / {@code SearchSettings} / {@code DocParseSettings} /
 *       {@code MemorySettings} / {@code ObservabilitySettings} 各一个配置节，
 *       子系统只消费自己那一节（接口隔离）。</li>
 *   <li><b>环境变量契约保持平铺不变</b>：嵌套节的 env 名 = 节前缀 + 内部
 *       字段名（{@code MEMORY_ENABLED} / {@code CHECKPOINTER_MYSQL_HOST}…），
 *       {@code .env.example} 无需任何迁移。</li>
 * </ul>
 *
 * <p>加载优先级：显式 overrides（测试/编程装配）&gt; 环境变量 &gt; {@code .env}。
 * 未知键被忽略。对应 Python 侧 {@code core/config.py}。
 */
public final class Settings {

    private static final Logger LOG = LoggerFactory.getLogger(Settings.class);

    // ── 合法取值集合（与 Python 侧常量一一对应） ──────────────────────

    /** 基座知道如何装配的 provider：OpenAI 兼容（deepseek/zhipu/openai/…）与原生协议适配（anthropic/gemini）。 */
    public static final Set<String> KNOWN_PROVIDERS = Set.of("deepseek", "zhipu", "openai", "openai-compatible", "moonshot", "qwen", "siliconflow", "anthropic", "gemini");
    /** 基座识别的 checkpointer 后端。 */
    public static final Set<String> KNOWN_CHECKPOINTER_BACKENDS = Set.of("memory", "mysql");
    /**
     * 注册表全部工具名（与 Python 注册表的键集一致，含未迁移条目）。
     * #103：名单单源下放到 Settings——TOOLKIT_ENABLED 在配置期即校验，
     * 装配期（Toolkits）只引用同一份名单。
     */
    public static final List<String> KNOWN_TOOLKIT_NAMES =
            List.of("calculator", "current_time", "json_query", "python_repl", "web_search");
    /**
     * 工具库搜索引擎实现清单（SEARCH_ENGINE_PRIORITY 的合法取值，#276 终局）：
     * Java 侧只实现了 tavily；duckduckgo 是 Python 侧的 ddgs 可选依赖引擎
     * （{@code pip install 'agent-base[search]'}），Java 配它会在启动时
     * 显式报错而不是构建途中炸出「第一期未迁移」。
     */
    public static final Set<String> KNOWN_SEARCH_ENGINES = Set.of("tavily", "searxng", "duckduckgo");
    public static final Set<String> KNOWN_ENVIRONMENTS = Set.of("development", "production");
    /** 沙箱实现白名单（P1-3）：noop=拒绝 EXEC，process=best-effort 子进程，docker=容器隔离。 */
    public static final Set<String> KNOWN_SANDBOX_PROVIDERS = Set.of("noop", "process", "docker");
    /** 基座知道如何装配的日志外送队列后端（ADR-015）。 */
    public static final Set<String> KNOWN_LOG_QUEUE_BACKENDS = Set.of("rabbitmq");
    /** 异步任务队列（WP3）允许的后端与任务类型。 */
    public static final Set<String> KNOWN_TASK_QUEUE_BACKENDS = Set.of("rabbitmq");
    public static final Set<String> KNOWN_TASK_TYPES =
            Set.of("memory_capture", "ingest", "scheduler", "retention");
    /** LOG_QUEUE_URL 的合法 scheme 白名单（对齐 Python KNOWN_LOG_QUEUE_URL_SCHEMES）。 */
    public static final Set<String> KNOWN_LOG_QUEUE_URL_SCHEMES = Set.of("amqp", "amqps");
    /** 交换机 / 队列名：AMQP 0-9-1 的合法字符集与长度上限。 */
    private static final java.util.regex.Pattern LOG_QUEUE_NAME_RE =
            java.util.regex.Pattern.compile("[A-Za-z0-9._-]{1,64}");
    /** vhost 名：允许路径分隔符（默认 vhost 是 "/"），空串表示沿用 URL 内嵌的。 */
    private static final java.util.regex.Pattern LOG_QUEUE_VHOST_RE =
            java.util.regex.Pattern.compile("[A-Za-z0-9._/-]{1,64}");
    /** ``amq.`` 前缀是 RabbitMQ 保留给预声明拓扑的命名空间，应用不得占用。 */
    private static final String LOG_QUEUE_RESERVED_PREFIX = "amq.";
    /** 记忆形成管线的模型分派档位（MEMORY_PIPELINE_PROFILE 的合法取值）。 */
    public static final Set<String> KNOWN_PIPELINE_PROFILES = Set.of("split", "all_main", "all_fast");
    /** 常见 OpenAI 兼容 provider 的 host（#110：base_url 缺 /v1 的启动期提示用）。 */
    private static final Set<String> KNOWN_OPENAI_HOSTS =
            Set.of("api.deepseek.com", "open.bigmodel.cn", "api.openai.com");

    /** 当配置校验失败时抛出（快速失败）。 */
    public static final class SettingsError extends IllegalArgumentException {
        public SettingsError(String message) { super(message); }
    }

    // ── 根级字段 ─────────────────────────────────────────────────────

    /** 要加载的模块名；顺序即装配顺序。 */
    public List<String> agentModules = List.of("chat");
    /** 模块包搜索顺序；默认只有基座自带的样板模块包。 */
    public List<String> agentModulePackages = List.of("agent_base.modules");
    /** 单轮 invoke 的图步数上限（含工具往返）。 */
    public int agentRecursionLimit = 25;
    /**
     * 单轮 run 的 handoff 次数上限（#68）：超限后 supervisor 收到结构化
     * 提示强制收敛出最终回答——supervisor↔子模块乒乓循环不再烧满全局
     * recursionLimit 才被用户看到。0 = 不限。
     */
    public int agentHandoffMaxPerRun = 10;
    /**
     * 工具循环检测阈值（条目 5）：连续以相同 (工具名, 参数) 调用达到阈值后，
     * 第 {@code threshold + 1} 次同参请求被拦截——不执行，回喂一条结构化
     * 提示 ToolMessage 引导模型换参数/换工具/直接收尾（判据单源
     * {@code ToolLoopDetector}）。0 = 关闭（逐字节旧行为）。
     */
    public int agentToolLoopThreshold = 2;
    /** 允许跨域调用本服务的来源（浏览器客户端，如 agent-base-ui）。 */
    public List<String> corsOrigins = List.of("http://localhost:3000");
    /** 运行环境：development | production。 */
    public String env = "development";
    /**
     * per-user 请求限流（次/分钟，#78 多用户硬前提）：0 = 不限（本机开发）。
     * 令牌桶按 user 维度在 invoke 入口 enforcement；production 必须显式
     * 配置（ensureProductionReady）——单用户无限并发是 LLM 成本与线程
     * 资源的无保护暴露面。
     */
    public int rateLimitPerMinute = 0;
    /**
     * 全局 run 并发上限（#79）：同时在途的 SSE 对话轮数——每轮 3 个线程
     * （生产者/心跳/消费者），50 并发用户=150+ 线程起，无上限时负载下
     * JVM 线程膨胀→GC 压力→全站抖动。饱和请求 429 + Retry-After（快速
     * 失败而非排队——排队只把超时推迟到客户端断连之后）。0 = 不限；
     * 默认 32 对单机部署是保守健康值。
     */
    public int agentRunConcurrency = 32;
    /**
     * SSE emitter 超时秒数（review R1-F7）：半开连接（客户端断网无 RST）
     * 不会触发 onError/onCompletion，在容器兜底前会一直占 #79 并发闸门
     * 额度——配置后 emitter 到点超时，触发 onTimeout → shutdown（打断
     * 生产者/心跳）→ produce 的 finally 恰好一次执行 onTerminate 释放
     * 闸门。0 = 关闭（默认，行为不变）。Python 无对应键，Java 侧扩展。
     */
    public int agentSseTimeoutSeconds = 0;

    public final LlmSettings llm = new LlmSettings();
    public final LlmFastSettings llmFast = new LlmFastSettings();
    public final CheckpointerSettings checkpointer = new CheckpointerSettings();
    public final ToolkitSettings toolkit = new ToolkitSettings();
    public final SearchSettings search = new SearchSettings();
    public final DocParseSettings docParse = new DocParseSettings();
    public final MemorySettings memory = new MemorySettings();
    public final PlannerSettings planner = new PlannerSettings();
    public final MinerSettings miner = new MinerSettings();
    public final TaskRoutingSettings taskRouting = new TaskRoutingSettings();
    public final SchedulerSettings scheduler = new SchedulerSettings();
    public final RetentionSettings retention = new RetentionSettings();
    public final ObservabilitySettings observability = new ObservabilitySettings();
    public final LogQueueSettings logQueue = new LogQueueSettings();
    public final RateLimitSettings rateLimit = new RateLimitSettings();
    public final IdempotencySettings idempotency = new IdempotencySettings();
    public final TaskQueueSettings taskQueue = new TaskQueueSettings();
    public final RunSettings run = new RunSettings();
    public final UsageSettings usage = new UsageSettings();
    public final MysqlPoolSettings mysqlPool = new MysqlPoolSettings();
    public final McpSettings mcp = new McpSettings();
    public final RedisSettings redis = new RedisSettings();
    public final GovernanceSettings governance = new GovernanceSettings();

    // ── 配置节 ───────────────────────────────────────────────────────

    /** LLM（openai 兼容）配置节：env 前缀 {@code LLM_}。 */
    public static final class LlmSettings {
        public String provider = "deepseek";
        /** API key（Secret 掩码类型：真值只经 value() 取，禁止写入日志）。 */
        public Secret apiKey = Secret.of("");
        public String baseUrl = "https://api.deepseek.com/v1";
        public String model = "deepseek-chat";
        /**
         * 主路径弹性包（#1/#73）：读超时（对齐 openai SDK 默认 600s）、
         * 瞬时错误重试次数（指数退避，ResilientLlm 同默认 max_retries=2）
         * 与全局并发信号量（防 429 连锁雪崩；快档独立信号量不受影响）。
         */
        public double mainTimeoutSeconds = 300.0;
        public int mainRetries = 2;
        public int mainConcurrency = 8;
        /**
         * 后台管线并发上限（WP2 条目 90，LLM_MAX_CONCURRENCY）：ResilientLLM
         * 信号量默认值；与 LLM_FAST_CONCURRENCY 同时配置时取较小值。
         */
        public int maxConcurrency = 2;
        /**
         * 模型上下文窗口（token，#4）：0 = 未配置，预算推导沿用
         * memory.contextMaxTokens 现状；配置后输入预算 =
         * min(contextMaxTokens, 窗口 - 输出预留)（ContextEngine.resolveInputBudget）。
         * 快档独立配置（LLM_FAST_MAX_CONTEXT_TOKENS）——免费档模型窗口普遍更小。
         */
        public int maxContextTokens = 0;
        /**
         * 估算 token 修正系数（#340）：provider 自有分词与 JTokkit 预算
         * 口径的系统性比值，乘在 ContextEngine 消息计量出口（含 +4/条 固定
         * 开销）。>1 = 预算更保守（更早修剪）；(0,10] 校验；默认 1.0 逐字节
         * 兼容。运维对账：llm_tokens_total{profile,direction="input"} 增速
         * vs 预算估算——差异登记簿 #340 行承载口径说明。
         */
        public double tokenFactor = 1.0;
        /**
         * fallback 链（#71，Java 单边增强）：主力重试耗尽后按序尝试的备用
         * 模型（openai 兼容三元组；api_key 留空共用主力 key）。每个元素
         * 独立构建运行时、usage 按实际生效模型记账。LLM_FALLBACKS 是
         * JSON 数组：[{"base_url":"…","api_key":"…","model":"…",
         * "max_context_tokens":0}]（max_context_tokens 可省）。
         */
        public List<LlmFallbackSpec> fallbacks = List.of();
        /**
         * 熔断器（#72，自研）：连续 N 次 run 级失败 → open 快速失败 →
         * 冷却到期 half-open 单发探测。0 = 禁用（默认开，阈值 5/冷却 30s
         * 对单 provider 部署是保守健康值）；逐链元素独立状态机——主力
         * open 时 fallback 链自动接管。
         */
        public int circuitFailureThreshold = 5;
        public long circuitCooldownSeconds = 30;
        /**
         * 流式 idle 超时（秒，#74）：provider 半途停止发 delta 且不断连接时
         * 的看门狗——0 = 禁用（旧行为，唯一兜底是 LLM_MAIN_TIMEOUT 的 600s
         * 总超时）。默认 30s；推理型模型 thinking 阶段可几十秒无 token，
         * 按模型特性调高。
         */
        public double streamIdleSeconds = 30.0;
    }

    /** #71 fallback 链的单个备用模型规格。 */
    public record LlmFallbackSpec(String baseUrl, Secret apiKey, String model, int maxContextTokens) {
    }

    /**
     * LLM 快速档配置节：env 前缀 {@code LLM_FAST_}（免费/低价模型吃批量
     * 任务）。它是优化不是依赖：baseUrl 与 model 两者皆非空才算已配置，
     * 未配置时使用 fast 档的调用方应回落主力模型。
     */
    public static final class LlmFastSettings {
        public Secret apiKey = Secret.of("");
        public String baseUrl = "";
        public String model = "";
        /** 免费档普遍按并发数限速：包装层用它做信号量限流。 */
        public int concurrency = 2;
        /** 快档模型上下文窗口（token，#4）；0 = 未配置（语义见主档同名字段）。 */
        public int maxContextTokens = 0;
        /** #340：快档估算修正系数（LLM_FAST_TOKEN_FACTOR；默认 1.0）。 */
        public double tokenFactor = 1.0;

        public boolean isConfigured() {
            return !baseUrl.strip().isEmpty() && !model.strip().isEmpty();
        }
    }

    /** 对话状态（checkpointer）配置节：env 前缀 {@code CHECKPOINTER_}。 */
    public static final class CheckpointerSettings {
        public String backend = "mysql";
        public String mysqlHost = "127.0.0.1";
        public int mysqlPort = 3306;
        public String mysqlUser = "root";
        public Secret mysqlPassword = Secret.of("");
        public String mysqlDatabase = "agent_base";
    }

    /** 工具池与工具库配置节：env 前缀 {@code TOOLKIT_} / {@code TOOL_}。 */
    public static final class ToolkitSettings {
        /**
         * 要装配进共享池的基座内置工具名。GUI 验收三轮 R3-D5：默认名单纳入
         * web_search——用户配好 TAVILY_API_KEY + SEARCH_ENGINE_PRIORITY 后
         * 联网搜索应开箱可用（此前引擎配置与工具装配两处解耦，忘配后者时
         * 搜索静默缺席且无启动告警）。未配 key 的部署由 Toolkits 装配期
         * 跳过（available() 检测 + WARN），不再启动失败。
         */
        public List<String> enabled = List.of("current_time", "calculator", "json_query", "web_search");
        /** 每次工具执行的挂钟时间预算，由池的包装器强制执行。 */
        public double timeoutSeconds = 30.0;
        /** 工具调用审计（M5）：每条调用落 tool_call_records 表。 */
        public boolean callLogEnabled = true;
        /**
         * 工具结果不可信标记（#84①，默认关）：外部数据类工具
         * （web_search/knowledge_search/MCP）的结果进上下文时头部包一行
         * 「非系统指令」标记——间接 prompt injection 的第一道护栏。事件与
         * 审计日志保持原文（标记只进模型上下文）。默认关闭观察一期：
         * 标记文本会进 prompt，开启前需灰度确认无行为回归。
         */
        public boolean toolResultUntrustedMarker = false;
        /**
         * 工具结果外置阈值（条目 6，码点）：单次工具结果超过该长度时全文
         * 外置进附件存储（module="tool_result" 哨兵行），ToolMessage 只留
         * 摘要块（首屏 + file_id 引用 + read_tool_result 分页指引，格式契约
         * 见 ContextEngine.SPILL_SUMMARY_PREFIX）。0 = 关闭（单键双义，
         * streamIdleSeconds/salienceExemptThreshold 先例）；存储未装配
         * （未知 checkpointer 后端）时外置自动停用。常量矩阵见
         * {@code toolkit.ToolResultLimits}。
         */
        public int toolResultSpillThreshold = 4000;
        /**
         * 危险工具审批门（A-#26）：{@code off}（默认，零行为变化）或逗号
         * 分隔的工具名名单——命中名单的工具调用在执行前把 run 暂停
         * （termination=paused，快照带 pending_approval 标记与悬挂
         * tool_calls），审批端点按 call_id 记录批准/拒绝后续跑。审批决定
         * 超 {@link #toolApprovalTimeoutSeconds} 未被续跑消费 = 视同拒绝。
         */
        public String toolApprovalMode = "off";
        /** 审批决定的有效期（秒；0 = 不过期）。 */
        public long toolApprovalTimeoutSeconds = 600;
        /** 工具韧性层（ADR-009）：瞬时错误指数退避重试开关。 */
        public boolean retryEnabled = true;
        public int retryMaxAttempts = 2;
        public double retryBackoffBaseSeconds = 0.5;
        public double retryBackoffCapSeconds = 8.0;
        public boolean retryOnTimeout = false;
        /** 连续失败黑名单：阈值 ≤0 禁用。 */
        public int blacklistThreshold = 3;
        public double blacklistCooldownSeconds = 60.0;
        public double blacklistMaxCooldownSeconds = 3600.0;
        /** 全局滚动窗口失败预算：预算 ≤0 禁用。 */
        public double globalFailureWindowSeconds = 60.0;
        public int globalFailureBudget = 10;
        public int argRepairMaxAttempts = 3;
        /** 向量工具路由（ADR-010，默认关）。 */
        public boolean routingEnabled = false;
        public int routingTopK = 5;
        public int routingRecentRounds = 3;
        /** 工具 few-shot（ADR-011，默认关）。 */
        public boolean fewshotEnabled = false;
        public int fewshotTopN = 2;
        public double fewshotMinScore = 0.30;
        public String fewshotPath = "";
    }

    /** 网络搜索（tools/search）配置节：env 前缀 {@code SEARCH_} / {@code TAVILY_}。 */
    public static final class SearchSettings {
        /**
         * 搜索引擎优先级：按顺序依次尝试，任一成功即返回。默认 tavily
         * （#30/#276：Java 侧唯一已实现引擎——旧默认 duckduckgo 指向不存在的
         * 引擎，照文档启用 web_search 必在启动时失败）。
         */
        public String enginePriority = "tavily";
        public Secret tavilyApiKey = Secret.of("");
        public double timeoutSeconds = 15.0;
        public double cacheTtlSeconds = 300.0;
        /**
         * 低质 URL/标题模式（逗号分隔，子串匹配，小写比较；A-32）：null=
         * 未配置，用基座保守默认（SearchPipeline.BASE_LOW_QUALITY_*）；
         * 非 null（含空串）=整体替换（空串=显式清空）。业务名单（字典站/
         * 拼音站类垃圾源）属部署方，不入基座。
         */
        public String lowQualityUrlPatterns;
        public String lowQualityTitlePatterns;
        /**
         * 搜索结果语义 rerank（A-31）：相关性打分后对短名单做 embedding
         * 余弦重排（复用记忆包 Embeddings，零新增 LLM 成本）。默认关——
         * 增一批嵌入调用（1+pool 条），量化随 #96 场景 eval；embedding
         * 未配置/嵌入失败时整体降级原序（不做部分重排）。
         */
        public boolean rerankEnabled = false;
        /** rerank 短名单池：对打分后前 pool 条重排（池外原序接尾）。 */
        public int rerankPool = 20;
        /**
         * 查询改写（A-52 多查询扩展）：开启后搜索前先让 LLM 把原查询改写成
         * {@link #queryRewriteVariants} 个变体，原查询 + 变体各自检索后按
         * URL 去重合并再打分/rerank。默认关——每轮多一次快档 LLM 调用 +
         * 多次引擎检索（延迟显著增加），量化随 #96 场景 eval；改写失败/
         * 不可解析回退仅原查询（与关闭态同结果）。
         */
        public boolean queryRewriteEnabled = false;
        /** 改写变体数上限（1..4；原查询恒在）。 */
        public int queryRewriteVariants = 2;
        public String searxngBaseUrl = "";
        public String searxngApiKey = "";
    }

    /** 文档解析（tools/parsing）配置节：env 前缀 {@code DOC_PARSE_}。 */
    public static final class DocParseSettings {
        /** 单个文档的输入大小封顶（字节）。 */
        public int maxInputBytes = 10 * 1024 * 1024;
        /** 解析输出的文本长度封顶（字符）。 */
        public int maxOutputChars = 50_000;
    }

    /** 记忆系统（memory/）配置节：env 前缀 {@code MEMORY_}。 */
    public static final class MemorySettings {
        public boolean enabled = true;
        public boolean embeddingEnabled = true;
        public String embeddingBaseUrl = "https://api.siliconflow.cn/v1";
        public Secret embeddingApiKey = Secret.of("");
        public String embeddingModel = "BAAI/bge-m3";
        public int embeddingDims = 1024;
        public int embeddingBatchSize = 16;
        public double embeddingTimeoutSeconds = 10.0;
        /** 单条查询向量的缓存条数上限（perf B3）：命中即省一次远端往返；0 = 关闭。 */
        public int embeddingCacheSize = 2048;
        public int recallTopK = 6;
        /** 召回最低分阈值（0..1）：低于该分数的候选不召回。 */
        public double recallMinScore = 0.5;
        /**
         * 高显著度豁免（#181）：salience ≥ 阈值的记忆豁免召回双门槛
         * （两道同豁：只豁证据门则总分门仍拦死 0.3 天花板，豁免无效）。
         * 画像类/高频常驻记忆与 query 无词面/向量交集时不再永不召回；
         * 豁免后仍按总分排序（零证据记忆自然排尾）。0 = 关闭（旧行为）。
         * 权衡：REST 可批量标 salience=1.0 旁路门槛——部署方自行约束。
         */
        public double salienceExemptThreshold = 0.9;
        /**
         * 记忆检索两段式精排（#37，默认关）：recallMemories 在 minScore
         * 双门槛之后、topK 截断之前，对过门槛的有证据候选做短名单内
         * min-max 归一 + 权重重排（#181 豁免条目不参与精排、按原序排尾，
         * 「仍保留」语义不变）。关闭时全链路零行为变化；Python 侧无此层。
         */
        public boolean rerankEnabled = false;
        /**
         * 精排短名单上限（#37）：Stage-1 排序后的前 N 条有证据候选进入
         * 精排；实际池不小于 {@link #recallTopK}（池 &lt; k 时全量精排，
         * 见 {@code Retrieval.rerankShortlist}）。必须 &gt; 0。
         */
        public int rerankPool = 24;
        /**
         * 去重硬阈值预筛（#38）：候选进整合 LLM 裁决前先做余弦预筛——与
         * 既有记忆最高相似 > dedupSkipCosine 直接 NONE（内容几乎相同，省
         * 一次 LLM 调用）。默认开（#48 敏感红线同款默认-on 风格）；无
         * embedding 时预筛自动旁路（照旧进 LLM）。
         */
        public boolean dedupPrefilter = true;
        /** 预筛的「几乎相同」余弦阈值（bge-m3 经验值；换 embedding 模型须重校）。 */
        public double dedupSkipCosine = 0.92;
        /**
         * 抽取候选二次 LLM 自检（A-43）：extract 与 consolidate 之间的批量
         * 快档审查（列表内去重/特异性剔除）。默认关——自检增一次 LLM 调用
         * 且抽取质量待 #96 场景 eval 度量后再定默认值；LLM 失败/输出不可
         * 解析回退原判全保留（自检绝不阻断主管线）。
         */
        public boolean extractionSelfCheck = false;
        public double weightVector = 0.40;
        public double weightKeyword = 0.30;
        public double weightRecency = 0.15;
        public double weightSalience = 0.15;
        /**
         * 访问频次先验（A-46 反馈回路）：召回记账（recall 即 touch，
         * access_count 活列）以 log 缩放因子作为第五个元数据先验线性入
         * 总分（不进 RRF 证据通道——证据语义不动）。默认关：components
         * 不产生 access 键，打分逐字节=四分量旧口径；开启时部署方需重配
         * 其余四权重腾出 weight_access 份额（和=1 校验强制），默认值待
         * #96 场景 eval 对比后定。
         */
        public boolean accessPriorEnabled = false;
        /** access 分量权重（[0,1]，参与和=1 校验；开关关时不生效）。 */
        public double weightAccess = 0.0;
        public int contextMaxChars = 3000;
        public int contextMaxTokens = 12_000;
        /** 注入快照缓存上限（成本治理 T2.1）：线程级冻结注入段的 LRU 容量。 */
        public int contextSnapshotMax = 256;
        public boolean captureEnabled = true;
        public int captureEveryTurns = 1;
        public String pipelineProfile = "split";
        public boolean summaryEnabled = true;
        public int summaryTriggerMessages = 12;
        /**
         * 摘要增量门槛（目录 #77）：距上次摘要的未覆盖消息数达到该值才
         * 重新更新——避免新料不足时的重复计算（这是重复计算的门槛，
         * 不是对话轮次上限；对话长度本身不受任何限制）。
         */
        public int summaryMinNewMessages = 4;
        public boolean profileEnabled = true;
        public int profileMaxChars = 1500;
        /** 遗忘策略：episodic 记忆的保留天数（0 表示不过期）。 */
        public int episodicTtlDays = 30;
        /**
         * 向量下推（#324/旧 #35）：启用后召回的混合打分候选池 = 向量 KNN
         * top-100 ∪ 无向量候选（检索容量天花板的结构性出口）。默认关闭
         * ——全量打分语义不变；外置向量库真下推（#323）就绪后按需打开。
         */
        public boolean vectorPushdown = false;
        /**
         * 关键词下推（#326/327/旧 #36）：启用后召回候选池先经
         * {@code MemoryStore.searchMemoryIds} 的关键词 top-200 收窄——
         * MySQL 走 ngram FULLTEXT（Java 单边增强，Python 侧无下推）。
         * 默认关闭——全量打分语义不变；与
         * vectorPushdown 独立（可只开一个，都开时候选池 = 两者并集）。
         */
        public boolean bm25Pushdown = false;
        public double timeDecayHalfLifeDays = 14.0;
        public int extractionMaxInputChars = 8000;
        public int extractionMaxMessages = 24;
        public int docChunkChars = 800;
        public int docChunkOverlap = 100;
        public int mysqlPoolSize = 5;
        /** 记忆身份鉴权（P0）：配置后所有用户作用域请求需附带 HMAC 签名。 */
        public Secret authSecret = Secret.of("");
        public int authReplayWindowSeconds = 300;
        /** nonce 重放缓存的 LRU 容量（#207）：超出即淘汰最旧指纹并计数。 */
        public int authReplayCacheLimit = 4096;
        /**
         * 敏感内容红线（#48）：记忆入库前对密钥/手机号/证件号做正则检查，
         * 命中即拒绝（抽取路径跳过 + rejected 审计；手工路径回提示文案）。
         * Java 先行单边增强（Python 侧无此层）。
         */
        public boolean sensitiveContentFilter = true;
        /**
         * 会话历史压缩（#328）：buildModelInput 修剪不收缩 checkpointer 里的
         * 历史本体——开启后轮次终态异步评估，超预算即把历史折叠为「压缩摘要
         * + 近 N 轮原文」写回（快照整行覆盖）。默认关（比照 vectorPushdown
         * 先例）：关闭时不装配压缩任务，全链路零行为变化。
         */
        public boolean compactionEnabled = false;
        /**
         * 压缩触发阈值（#328）：历史 token 估算 &gt; 输入预算 × ratio 即触发
         * （(0,1) 开区间——1.0 永不触发、0 必触发均非法）。
         */
        public double compactionRatio = 0.7;
        /**
         * 压缩写回保留的近 N 轮原文（#328）：「轮」= 从一条 UserMessage 到
         * 下一条 UserMessage 之前；窗口锚定在 UserMessage 起点、工具配对
         * 不拆散。其余历史折叠进摘要。
         */
        public int compactionKeepRecentTurns = 3;
        /**
         * 四域预算拆分（条目 15）——SYSTEM 域：systemPrompt 的独立硬顶
         * （token）。默认 0 = 只做收口扣减（R2-F1：窗口生效时 system 计入
         * 输入总预算，挤占历史体，不截断 prompt 本体——ContextEngine
         * .budgetAfterSystem）；&gt;0 = 另设硬顶，计得的 systemTokens 超顶即
         * SettingsError（system 不可超=硬性，超限是配置错误不是裁剪场景）。
         */
        public int contextBudgetSystemTokens = 0;
        /**
         * 四域预算拆分（条目 15）——HISTORY 域：历史体（尾部预算段）的独立
         * 上限（token）。默认 0 = 沿用 {@link #contextMaxTokens} 语义；
         * &gt;0 时 resolveInputBudget 结果额外 min 封顶该值（与窗口无关）。
         */
        public int contextBudgetHistoryTokens = 0;
        /**
         * 四域预算拆分（条目 15）——TOOL_RESULTS 域：单条工具结果的观测上限
         * （token）。默认 0 = 零开销零日志；&gt;0 时工具结果超限 LOG.warn
         * （ContextEngine.warnIfToolResultOverCap，含 #84 不可信标记行）——
         * <b>不截断不外置</b>，结果外置由条目 6 承接，告警是过渡态观测面。
         */
        public int contextBudgetToolResultTokens = 0;
        /**
         * 四域预算拆分（条目 15）——INJECTION 域：注入块（冻结段/召回段）的
         * token 上限。默认 0 = 沿用 {@link #contextMaxChars} 字符口径；&gt;0
         * 时 MemoryService 按 ceil(capTokens × 5/3) 折算字符上限并与
         * {@link #contextMaxChars} 取小（CJK 0.6 token/char 的保守换算上界；
         * MemoryContext.pack 既有收缩序不变）。
         */
        public int contextBudgetInjectionTokens = 0;
        public int extractMaxAttempts = 2;
        public double extractTimeoutSeconds = 30.0;
        public String extractFallback = "none";
    }

    /** planner 模块的预算与防护（M9）：env 前缀 {@code PLANNER_}。 */
    public static final class PlannerSettings {
        /** 单次拆解的子任务上限（含重排后的总量）。 */
        public int maxSubtasks = 5;
        /** 单个子任务的工具轮数上限：耗尽即该子任务 failed。 */
        public int subtaskToolRounds = 8;
        /** 重规划预算：耗尽后走 best-effort synthesize。 */
        public int maxReplans = 2;
        public boolean replanOnVerdictFail = true;
        /** 空输出门的最小摘要长度门槛；0 = 只拦空白输出。 */
        public int minSummaryChars = 0;
        /**
         * 计划审批门（A-#62）：开启后 plan 节点拆解出任务即暂停
         * （termination=paused，pending_approval 标记 resume_node=execute），
         * 审批端点 POST .../approvals/plan {decision} 决定后续跑——批准
         * 照常执行子任务；拒绝把未完成任务标记 FAILED（summary=计划被用户
         * 拒绝），正常 replan 路由接管（修订版计划再次暂停等批准，预算
         * 有界）。默认关（零行为变化）。
         */
        public boolean planApproval = false;
        /**
         * 语义判分（#63）：空=关（默认，只跑字数门）；"llm" = check 节点
         * 对通过字数门的输出做一次 LLM 判分（done/failed/partial 三态；
         * partial 定向补做一轮）。判分调用走模块主档模型（ModuleContext
         * 无快档通道，登记差异）。
         */
        public String verdict = "";
    }

    /**
     * miner 模块（ADR-014 数据挖掘管线）的预算与防护：env 前缀 {@code MINER_}。
     *
     * <p>super-step 语义与 planner 同源：抽取扇出内联在节点里（有界并发），
     * 外层图恒定 5 个节点步，recursion_limit 不随候选数膨胀。抓正文工具来自
     * MCP（{@code MCP_SERVERS_JSON} 的 fetch server），{@code fetchToolName}
     * 是它在共享池里的完整名字（默认 {@code web_fetch} = server 名 {@code web}
     * + 工具名 {@code fetch}）；池里缺席时 extract 降级为「仅用搜索摘要抽取」
     * 并逐候选记录降级原因，不会失败。
     */
    public static final class MinerSettings {
        /** 发现阶段的候选实体上限（发现无界、抽取有界——单轮成本的硬闸）。 */
        public int maxCandidates = 40;
        /** scope 阶段产出的种子查询数上限。 */
        public int seedQueryCount = 6;
        /** extract 节点内并发抓取/抽取的协程数上限。 */
        public int extractConcurrency = 4;
        /** 抓回正文送 LLM 前的字符截断（同时约束单次 fetch 与模型输入）。 */
        public int fetchMaxChars = 20000;
        /** fetch 工具在共享池里的完整名字（MCP server 名 + 工具名）。 */
        public String fetchToolName = "web_fetch";
        /** 产物目录（csv/json/md 三份）。相对路径相对进程 cwd。 */
        public String artifactDir = "./artifacts/miner";
        /** 薄记录补源：首源只抽出骨架行（非空字段 ≤1）时定向补搜一次。 */
        public boolean thinExtractRetry = true;
    }

    /**
     * 长任务路由（ADR-014 决策 9）：env 前缀 {@code TASK_ROUTING_}。
     *
     * <p>chat 主入口的「挖掘意图 → miner 图」自动分流（与 planner 的难度
     * 分流同一条 auto 链，挖掘优先级更高）。判定是规则（可配置正则），
     * 不用 LLM verdict；{@code mode="chat"} 显式绕过；miner 模块缺席时静默
     * 降级。
     */
    public static final class TaskRoutingSettings {
        /** auto 模式下启用挖掘意图检测。 */
        public boolean enabled = true;
        /** 挖掘意图正则（find 命中即路由 miner）。 */
        public String patterns = "\\A(?!.*(不要|不想|不需要|不用|无需|暂不|先不)).*"
                + "(?:"
                + "(挖掘|采集|抓取|爬取|搜集|收集|盘点|梳理|汇总|整理|抽取)"
                + "[^\\n]{0,24}"
                + "(名单|名录|获奖者|获得者|专家|人才|学者|院士|领军|企业|机构)"
                + "|"
                + "(姓名|单位|职务|导师|研究领域|入选年份)[^\\n]{0,20}"
                + "(单位|职务|导师|研究领域|入选年份)[^\\n]{0,20}"
                + "(职务|导师|研究领域|入选年份|联系方式)"
                + "|"
                + "(名单|名录|获奖者|获得者|专家|人才|学者|院士)"
                + "[^\\n]{0,16}"
                + "(表格|结构化|csv|CSV|数据集)"
                + ")";
    }

    /** 事件触发器（ADR-007）配置节：env 前缀 {@code SCHEDULER_}。 */
    public static final class SchedulerSettings {
        /** 总开关（默认关闭；启用但任务声明为空 = 空转关闭，不报错）。 */
        public boolean enabled = false;
        /** 任务声明（JSON 数组）：[{"name","type","schedule","params"}]。 */
        public String jobsJson = "";
    }

    /**
     * 对话保留期清理配置节：env 前缀 {@code RETENTION_}（perf B2 / WP2 条目 19）。
     *
     * <p>删数据的功能默认关闭、且默认 dry_run：两道闸都要显式打开。
     */
    public static final class RetentionSettings {
        public boolean enabled = false;
        public boolean dryRun = true;
        /** 线程超过这么多天没有新对话即视为过期（下限 1）。 */
        public int maxIdleDays = 90;
        /** 单次运行最多处理的线程数。 */
        public int batchSize = 50;
        /** 审计/版本表保留期（WP2 条目 19）：默认关闭 + 默认 dry_run。 */
        public boolean auditEnabled = false;
        public int auditDays = 90;
    }

    /** 可观测性配置节：env {@code LOG_JSON} / {@code HEALTH_PROBE_MODEL}。 */
    public static final class ObservabilitySettings {
        public boolean logJson = false;
        /** /health 是否真实探测 LLM 端点可达性（会打真实网络，默认关闭）。 */
        public boolean healthProbeModel = false;
        /** 模型探活超时（毫秒，默认 3000，与历史固定 3s 兼容）。 */
        public int healthProbeModelTimeoutMs = 3000;
        /** 模型探活异常后的重试次数（默认 0 = 不重试，兼容历史行为）。 */
        public int healthProbeModelRetries = 0;
        /**
         * 外部模型依赖与核心 readiness 分离开关：true 时 components.model 仍如实
         * 报告状态，但不把整体 /health status 拖成 degraded（默认 false 兼容监控）。
         */
        public boolean healthProbeModelSoft = false;
        /** /metrics 的 Bearer 鉴权令牌（WP4 条目 119）：为空 = 不鉴权。 */
        public Secret metricsToken = Secret.of("");
        /** 慢请求告警阈值（秒，WP4 条目 115）：仅对非 SSE 响应生效。 */
        public double slowRequestThresholdSeconds = 1.0;
        /** LangSmith 追踪状态（由环境开关控制；基座不导入厂商 SDK，只记状态）。 */
        public boolean langsmithTracing = false;
        public Secret langsmithApiKey = Secret.of("");
    }

    /**
     * 日志外送队列配置节：env 前缀 {@code LOG_QUEUE_}（ADR-015）。
     *
     * <p>队列只做日志外送——单向、尽力而为、默认关闭、不是任务系统（ADR-007
     * 的进程内调度器不变）。与 Redis 的"启用即承诺"相反：启用后连不上
     * RabbitMQ <b>不</b>阻塞启动，后台线程自动重连、{@code /health} 报
     * {@code error}——日志是旁路数据，不应让它决定服务能否提供服务。
     */
    public static final class LogQueueSettings {
        public boolean enabled = false;
        public String backend = "rabbitmq";
        /**
         * 连接串（amqp:// | amqps:// TLS）。密码既可内嵌在 URL，也可用独立的
         * LOG_QUEUE_PASSWORD（两者都配时 LOG_QUEUE_PASSWORD 优先）。类型是
         * Secret 而不是 String：诊断导出与 toString 不泄露内嵌密码（护栏：
         * 含密码的 URL 不进任何日志、错误信息或文档）。
         */
        public Secret url = Secret.of("amqp://agentbase:agentbase@127.0.0.1:5672/%2F");
        public Secret password = Secret.of("");
        public String exchange = "agent-base.logs";
        public String queue = "agent-base.logs.app";
        /** 非空时覆盖 URL 内嵌的 vhost（多环境隔离，见部署文档）。 */
        public String vhost = "";
        /** 进程内有界队列容量：满了之后新日志计数丢弃，绝不阻塞调用线程。 */
        public int queueSize = 10_000;
        public int batchSize = 200;
        public double flushIntervalSeconds = 0.5;
        public double reconnectMaxSeconds = 30.0;
        public double drainTimeoutSeconds = 5.0;
        /** 日志文件保留天数（WP3 条目 73）：0 = 关闭（默认）；>0 时清理早于该天数的文件。 */
        public int retentionDays = 0;

        /** 实际生效的密码：LOG_QUEUE_PASSWORD 非空时优先，否则取 URL 内嵌的。 */
        public String effectivePassword() {
            String explicit = password.value();
            if (explicit != null && !explicit.isEmpty()) {
                return explicit;
            }
            return urlPassword(url.value());
        }
    }

    /** 取出连接串里内嵌的密码（无则空串）；只供占位密码校验比对用，绝不写进报错或日志。 */
    private static String urlPassword(String url) {
        try {
            java.net.URI uri = java.net.URI.create(url);
            String raw = uri.getRawUserInfo();
            if (raw == null) {
                return "";
            }
            int colon = raw.indexOf(':');
            if (colon < 0) {
                return "";
            }
            return percentDecode(raw.substring(colon + 1));
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static String percentDecode(String value) {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '%' && i + 2 < value.length()) {
                int hi = Character.digit(value.charAt(i + 1), 16);
                int lo = Character.digit(value.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    bytes.write((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            byte[] raw = String.valueOf(c).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            bytes.write(raw, 0, raw.length);
        }
        return bytes.toString(java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * 限流配置节：env 前缀 {@code RATE_LIMIT_}（WP1 令牌桶，默认关闭）。
     *
     * <p>默认关闭（{@code RATE_LIMIT_ENABLED=false}）：关闭时不挂中间件、不产生
     * Redis 往返。开启后按 {@code user_id} + 路由模板做令牌桶（Redis Lua 原子，
     * Redis 缺席按 {@code fail_open} 回退进程内或放行）；超限返回 429 +
     * {@code Retry-After}。
     */
    public static final class RateLimitSettings {
        public boolean enabled = false;
        public int requestsPerMinute = 60;
        public int burst = 10;
        public boolean failOpen = true;
        public List<String> protectedPrefixes = List.of("/v1/agents/", "/v1/runs", "/v1/usage");
    }

    /**
     * 幂等键配置节：env 前缀 {@code IDEMPOTENCY_}（WP1，默认关闭）。
     *
     * <p>默认关闭（{@code IDEMPOTENCY_ENABLED=false}）：关闭时不读
     * {@code Idempotency-Key} 头、不产生 Redis 往返。开启后对受保护路径的请求
     * 按 {@code Idempotency-Key} 做 {@code SET NX EX} 占位（值 = 请求指纹），
     * 重复键返回 409 或等待结果指针；完成后写结果指针（短 TTL）。
     */
    public static final class IdempotencySettings {
        public boolean enabled = false;
        public int ttlSeconds = 300;
        public List<String> protectedPrefixes = List.of("/v1/agents/", "/v1/runs", "/v1/usage");
    }

    /**
     * 异步任务队列配置节：env 前缀 {@code TASK_QUEUE_}（WP3，默认关闭）。
     *
     * <p>默认关闭（{@code TASK_QUEUE_ENABLED=false}）：关闭时不连 RabbitMQ，
     * capture / ingest / scheduler / retention 全部保留进程内回退。开启后按
     * {@code TASK_QUEUE_TASK_TYPES} 选择走队列的任务类型；连不上 RabbitMQ 不
     * 阻塞启动（与 ADR-015 日志外送同口径），后台重连并在 {@code /health} 报 error。
     */
    public static final class TaskQueueSettings {
        public boolean enabled = false;
        public String backend = "rabbitmq";
        public Secret url = Secret.of("amqp://agentbase:agentbase@127.0.0.1:5672/%2F");
        public Secret password = Secret.of("");
        public String vhost = "";
        public String exchange = "agent-base.tasks";
        public String eventsExchange = "agent-base.events";
        public String deadLetterExchange = "agent-base.dlx";
        public String captureQueue = "tasks.memory_capture";
        public String ingestQueue = "tasks.ingest";
        public String schedulerQueue = "tasks.scheduler";
        public String retentionQueue = "tasks.retention";
        public List<String> taskTypes = List.of("memory_capture", "ingest", "scheduler", "retention");
        public List<Integer> retryDelaysSeconds = List.of(30, 120, 600);
        public int maxAttempts = 3;
        public int prefetchCount = 1;
        public double taskTimeoutSeconds = 300.0;
        public double reconnectMaxSeconds = 30.0;
        /** 内嵌 worker（D1=A，默认 true）：false 时由独立 worker 主类消费。 */
        public boolean embeddedWorker = true;

        /** 实际生效的密码：TASK_QUEUE_PASSWORD 非空时优先，否则取 URL 内嵌的。 */
        public String effectivePassword() {
            String explicit = password.value();
            if (explicit != null && !explicit.isEmpty()) {
                return explicit;
            }
            return urlPassword(url.value());
        }
    }

    /**
     * Run 存储/执行内核配置节：env 前缀 {@code RUN_}（0.6.0 主干改造 W1 起）。
     *
     * <p>W1 只登记存储内核实际消费的键（claim 次数、租约时长、THREAD_BUSY
     * 重试与用户配额）；W2/W3/W5 的其余 {@code RUN_*} 键随对应阶段追加。
     */
    public static final class RunSettings {
        /** 单 run 最大 claim 次数（claim 时 attempt+1，超过不再认领）。 */
        public int maxAttempts = 3;
        /** 租约时长（秒）：claim 时 lease_expires_at = NOW(6) + 本值。 */
        public int leaseSeconds = 60;
        /** 心跳周期（秒，W2）：HeartbeatLoop tick；租约/4。 */
        public int heartbeatSeconds = 15;
        /** THREAD_BUSY 重试上限（不占 attempt；达到后 failed/thread_busy）。 */
        public int busyMaxRetries = 10;
        /** THREAD_BUSY 重排的 outbox available_at 延迟（秒）。 */
        public int busyRetrySeconds = 3;
        /** 每用户 occupying run 上限（0 = 不限）；超限 429 rate_limited。 */
        public int maxActivePerUser = 3;
        /** 执行模式（W3）：inline（默认，请求线程内执行）/ queue（outbox+MQ+worker）。 */
        public String executionMode = "inline";
        /** queue 模式租约过期自动重排接管（默认 true；inline 忽略）。 */
        public boolean autoTakeover = true;
        /** queue 模式 AMQP 连接串；queue 模式必填（缺失启动 fail-fast）。 */
        public Secret queueUrl = Secret.of("");
        /** 独立 Run 队列名（独立交换机 agent-base.runs，routing key run.execute）。 */
        public String queueName = "agent-base.runs.execute";
        /** 维护线程周期（秒）。 */
        public int reaperIntervalSeconds = 15;
        /** worker 并发 run 数（= prefetch）。 */
        public int workerConcurrency = 2;
        /** 仅 RunWorkerMain 读：维护角色开关。 */
        public boolean workerMaintenanceEnabled = true;
        /** 仅 RunWorkerMain 读：outbox relay 角色开关。 */
        public boolean workerRelayEnabled = true;
        /** 仅 app queue 模式读：兜底 outbox relay 开关（默认 true）。 */
        public boolean outboxRelayEnabled = true;
        /** worker SIGTERM drain 等待秒数（默认 25，必须 < compose stop_grace_period 45s）。 */
        public int drainTimeoutSeconds = 25;
        /** 陈旧 queued 判定秒数（按 queued_at）。 */
        public int queueStaleSeconds = 60;
        /** 每轮 reaper 最多处理过期租约数（限流）。 */
        public int reaperBatch = 50;
        /** 终态 run 保留天数。 */
        public int retentionDays = 30;
        /** 事件保留天数（≥ run 保留期，30/30 对齐）。 */
        public int eventsRetentionDays = 30;
        /** interrupted 超过该秒数未处理 → failed/interrupted_expired（默认 24h）。 */
        public int interruptedTtlSeconds = 86400;
        /** queue 模式 attached 实时流传输（W4）：redis-stream（默认）/ off（提交视图降级）。 */
        public String liveStream = "redis-stream";
        /** /v1/runs/{id}/events 静默巡检间隔（毫秒，默认 2000）。 */
        public int sseIdleProbeMs = 2000;
        /** 每用户并发 /events 订阅上限（默认 3）。 */
        public int sseMaxPerUser = 3;
        /** /events 回放分页大小（默认 200）。 */
        public int sseReplayBatch = 200;
        /** 单 run 事件裁剪水位阈值（默认 2000；超限按 seq 最旧成批删除）。 */
        public int eventsPruneKeep = 2000;
    }

    /** Usage 计量批刷配置节（W5）：env 前缀 {@code USAGE_}。 */
    public static final class UsageSettings {
        public boolean enabled = true;
        public int flushIntervalMs = 1000;
        public int batchSize = 200;
        public int queueCapacity = 4096;
        public int windowSeconds = 60;
    }

    /**
     * MySQL 连接池配置节：env 前缀 {@code MYSQL_POOL_}（WP2 统一池工厂）。
     *
     * <p>各组件（core store / toollog / memory / filestore）默认沿用既有池大小
     * （{@code size=0} 表示不覆盖）；显式设置 {@code MYSQL_POOL_SIZE} 后统一池上限
     * 按该值生效，组件级 {@code *_SIZE} 可单独覆盖。{@code minSize} 为 0 表示不预建。
     */
    public static final class MysqlPoolSettings {
        public int size = 0;
        public int minSize = 0;
        public double acquireTimeoutSeconds = 10.0;
        public double connectTimeoutSeconds = 10.0;
        public int coreSize = 0;
        public int toollogSize = 0;
        public int memorySize = 0;
        public int filestoreSize = 0;
    }

    /** MCP 工具来源配置节：env 前缀 {@code MCP_}（stdio 先行，见 toolkit/mcp）。 */
    public static final class McpSettings {
        public boolean enabled = false;
        public String serversJson = "";
    }

    /** REDIS_URL 的合法 scheme 白名单（对齐 Python KNOWN_REDIS_URL_SCHEMES）。 */
    public static final Set<String> KNOWN_REDIS_URL_SCHEMES =
            Set.of("redis", "rediss", "unix");

    /**
     * Redis 共享状态服务配置节：env 前缀 {@code REDIS_}（ADR-012 Java 对等
     * 移植）。Redis 在基座承载的是<b>治理状态外置</b>（成本计数 / nonce 防
     * 重放 / 分布式锁 / 注入快照 / SSE 事件镜像），不是对话或记忆的持久化
     * 后端——checkpointer 与存储的后端清单不变。默认开启（启用即承诺：
     * 连不上即启动失败）；单机无 Redis 的部署设 {@code REDIS_ENABLED=false}，
     * 全部回退进程内实现（单进程口径，行为与未移植前一致）。
     */
    public static final class RedisSettings {
        public boolean enabled = true;
        /** 连接串（redis:// | rediss:// TLS）。密码可内嵌在 URL 或独立 REDIS_PASSWORD。 */
        public String url = "redis://127.0.0.1:6379/0";
        /** 独立密码（配了优先于 URL 内嵌；Secret 掩码类型）。 */
        public Secret password = Secret.of("");
        /** 命令超时秒：治理路径（预算门 / nonce 校验）绝不因 Redis 慢拖垮请求。 */
        public double socketTimeoutSeconds = 3.0;
        /** 连接池上限（对齐 Python pool_max_connections）。 */
        public int poolMaxConnections = 20;
        /** 键前缀：同一实例多应用共享时的命名空间隔离；全部键与频道自动拼接。 */
        public String keyPrefix = "agent_base:";
        /** 分布式锁兜底 TTL 秒（持有者崩溃后锁自动过期，防死锁）。 */
        public int lockTtlSeconds = 300;
        /** 抢锁最长等待秒：超时放弃（捕获锁可跳过本轮）。 */
        public double lockAcquireTimeoutSeconds = 30.0;
        /** 注入快照缓存 TTL 秒：跨 worker 共享后由 TTL 而非 LRU 容量限界。 */
        public int snapshotTtlSeconds = 86400;
    }

    /** 治理/安全/预算/沙箱配置节（W7–W12 扩展；默认值向后兼容）。 */
    public static final class GovernanceSettings {
        public String authMode = "hmac";
        public String apiKeysJson = "";
        public String jwtJwksUrl = "";
        public String jwtIssuer = "";
        public String jwtAudience = "";
        public String jwtSecret = "";
        public String rolePermissionsJson = "";
        public String tenantDefault = "default";
        public String piiRedactionMode = "log";
        public String toolPolicyMode = "enforce";
        public String toolPolicyRulesJson = "";
        public String toolTrustMode = "mark";
        public String promptInjectionMode = "warn";
        public int toolMaxCallsPerRun = 64;
        public int toolMaxCallsPerMinute = 60;
        public int toolMaxResultBytes = 100000;
        public String sandboxProvider = "noop";
        public String sandboxDockerImage = "python:3.12-alpine";
        public double sandboxTimeoutSeconds = 30.0;
        public int sandboxMemoryMb = 256;
        public double sandboxCpus = 1.0;
        public boolean sandboxNetwork = false;
        public boolean auditEnabled = true;
        public int auditRetentionDays = 90;
        public int approvalTtlSeconds = 600;
        public String budgetEnforcement = "enforce";
        public String budgetDefaultPeriod = "month";
        public double budgetDefaultLimitUsd = 0.0;
        public int budgetReservationTtlSeconds = 300;
        public String llmPricingJson = "";
        public String llmTokenizer = "auto";
        public int llmOutputReserveTokens = 4096;
        public double llmContextSafetyRatio = 1.0;
        public String llmCircuitStateStore = "local";
        public boolean debugReplayEnabled = false;
        public boolean supervisorDurableSubagents = false;
        public int supervisorMaxParallelSubagents = 2;
        public int supervisorAgentTimeoutSeconds = 120;
        public boolean toolArgRepairLlm = false;
    }

    // ── 加载 ─────────────────────────────────────────────────────────

    /** 从 overrides + 环境变量 + 工作目录 .env 加载并校验（默认路径）。 */
    public static Settings load(Map<String, String> overrides) {
        return load(overrides, Path.of(".env"));
    }

    /**
     * 从三层来源合并加载：{@code overrides} &gt; 环境变量 &gt; dotenv 文件
     * （{@code envFile} 传 null 禁用 .env 加载，测试用）。
     */
    public static Settings load(Map<String, String> overrides, Path envFile) {
        Map<String, String> flat = new LinkedHashMap<>();
        if (envFile != null) {
            for (Map.Entry<String, String> e : readDotEnv(envFile).entrySet()) {
                // F10：空字符串 = 未设置（docker compose 惯用的 KEY= 形态）。
                if (e.getValue() != null && !e.getValue().isEmpty()) {
                    flat.put(e.getKey(), e.getValue());
                }
            }
        }
        // 环境变量里的 null 值不可能出现，但显式排除空覆盖语义与 Python 一致。
        for (Map.Entry<String, String> e : System.getenv().entrySet()) {
            // F8：宿主裸 ENV（如 /root/.bashrc）不是配置契约键，剔除；
            // .env 与 overrides 的 ENV 不受影响。
            if ("ENV".equals(e.getKey())) {
                continue;
            }
            if (e.getValue() != null && !e.getValue().isEmpty()) {
                flat.put(e.getKey(), e.getValue());
            }
        }
        if (overrides != null) {
            flat.putAll(overrides);
        }
        Settings s = new Settings();
        applyFlat(s, liftLegacyFlatFields(flat));
        s.ensureValid();
        return s;
    }

    /**
     * 兼容垫片（写入侧）：把平铺的 env 键按前缀归位到对应配置节。
     * 对应 Python 侧 {@code Settings._lift_legacy_flat_fields}。
     * 注意 {@code llm_fast_} 必须排在 {@code llm_} 之前。
     */

    // ── A-#118：诊断配置导出（敏感键逐键掩码）──────────────────────────

    /**
     * 诊断配置导出（A-#118，GET /v1/system/config 的载荷）：节名（camel）
     * → 字段（snake）→ 值。{@link Secret} 族字段逐键掩码为 "***"——按
     * <b>字段类型</b>判定不靠名单（新增敏感键自动被掩）；其余值原样。
     * 导出面只读、不含运行时状态；reflection 只走本类内声明的节字段
     * （新增配置节自动进导出面）。
     *
     * <p>容器值（List/Map）递归消毒，非简单类型（如 record——{@code
     * LlmFallbackSpec} 内嵌 Secret）渲染为 {@code String.valueOf}（Secret
     * 的 toString 恒 "***"，掩码语义穿透嵌套）——保证 Jackson 可序列化
     * （FAIL_ON_EMPTY_BEANS 下裸 Secret 会 500，审查 P1 修复）。
     */
    public Map<String, Object> exportForDiagnostics() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (java.lang.reflect.Field sectionField : Settings.class.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(sectionField.getModifiers())
                    || !sectionField.getType().getName()
                            .startsWith(Settings.class.getName() + "$")) {
                continue;
            }
            try {
                sectionField.setAccessible(true);
                Object section = sectionField.get(this);
                Map<String, Object> values = new LinkedHashMap<>();
                for (java.lang.reflect.Field f : sectionField.getType().getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                        continue;
                    }
                    f.setAccessible(true);
                    values.put(camelToSnake(f.getName()),
                            sanitizeExportField(sectionField.getName(), f.getName(), f.get(section)));
                }
                out.put(sectionField.getName(), values);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException("config export failed", e);
            }
        }
        return out;
    }

    /** 导出值消毒：Secret 掩码、容器递归、非 Jackson 简单类型转字符串。 */
    private static Object sanitizeExportValue(Object value) {
        if (value == null || value instanceof Secret || value instanceof String
                || value instanceof Number || value instanceof Boolean) {
            return value instanceof Secret ? "***" : value;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(sanitizeExportValue(item));
            }
            return out;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                out.put(String.valueOf(entry.getKey()), sanitizeExportValue(entry.getValue()));
            }
            return out;
        }
        return String.valueOf(value);
    }

    /**
     * 导出字段级消毒（审查 F-05）：String 型字段里有两处凭据不经
     * {@link Secret} 类型体系——redis.url 的 userinfo 凭据段与
     * mcp.servers_json 各 server 的 env 值。按 (节名, 字段名) 定点脱敏，
     * 连接串 host:port 与命令/参数保留可诊断；其余值走
     * {@link #sanitizeExportValue}（Secret 掩码语义不变）。
     */
    private static Object sanitizeExportField(String section, String field, Object value) {
        if ("redis".equals(section) && "url".equals(field) && value instanceof String url) {
            return maskUrlCredentials(url);
        }
        if ("mcp".equals(section) && "serversJson".equals(field) && value instanceof String json) {
            return maskMcpServersEnv(json);
        }
        return sanitizeExportValue(value);
    }

    /**
     * 掩码 URL 的 userinfo 凭据段：{@code redis://user:pass@host:port/0}
     * → {@code redis://***@host:port/0}（host/port/db 保留可读）；无
     * userinfo 的 URL 原样返回。日志/异常面与诊断导出面共用（审查 F-04）。
     */
    public static String maskUrlCredentials(String url) {
        return url == null ? "" : url.replaceAll("://[^/@]*@", "://***@");
    }

    /**
     * mcp.servers_json 的凭据掩码（审查 F-05 + 对抗复审收口）：env 值逐键
     * "***"；server.url 的 userinfo 凭据段经 {@link #maskUrlCredentials}；
     * args 逐项过同一掩码（命令行里的带凭据 URL）。server 名、transport、
     * 非凭据 args 保留可诊断。解析失败整体 "***"（不泄露原文片段）。
     */
    private static String maskMcpServersEnv(String json) {
        try {
            com.fasterxml.jackson.databind.JsonNode root =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
            if (!root.isObject()) {
                return "***";
            }
            com.fasterxml.jackson.databind.node.ObjectNode masked =
                    ((com.fasterxml.jackson.databind.node.ObjectNode) root).deepCopy();
            masked.fieldNames().forEachRemaining(name -> {
                com.fasterxml.jackson.databind.JsonNode server = masked.get(name);
                if (server == null || !server.isObject()) {
                    return;
                }
                com.fasterxml.jackson.databind.node.ObjectNode serverNode =
                        (com.fasterxml.jackson.databind.node.ObjectNode) server;
                if (server.has("env") && server.get("env").isObject()) {
                    com.fasterxml.jackson.databind.node.ObjectNode env =
                            ((com.fasterxml.jackson.databind.node.ObjectNode) server.get("env")).deepCopy();
                    env.fieldNames().forEachRemaining(key -> env.put(key, "***"));
                    serverNode.set("env", env);
                }
                // 对抗复审：url 内嵌凭据（如 https://ops:token@host/mcp）与
                // args 里的带凭据 URL 同样泄露——过 userinfo 掩码。
                if (server.has("url") && server.get("url").isTextual()) {
                    serverNode.put("url", maskUrlCredentials(server.get("url").asText()));
                }
                if (server.has("args") && server.get("args").isArray()) {
                    com.fasterxml.jackson.databind.node.ArrayNode args =
                            ((com.fasterxml.jackson.databind.node.ArrayNode) server.get("args")).deepCopy();
                    for (int i = 0; i < args.size(); i++) {
                        if (args.get(i).isTextual()) {
                            args.set(i, com.fasterxml.jackson.databind.node.TextNode
                                    .valueOf(maskUrlCredentials(args.get(i).asText())));
                        }
                    }
                    serverNode.set("args", args);
                }
            });
            return masked.toString();
        } catch (Exception e) {
            return "***";
        }
    }

    /** camelCase → snake_case（导出键与 env 键约定一致）。 */
    static String camelToSnake(String name) {
        return name.replaceAll("([a-z0-9])([A-Z])", "$1_$2")
                .toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * 整键跨节迁移（F2）：旧契约键 LLM_HEALTH_PROBE_MODEL 保留生效，路由到
     * observability.health_probe_model；新契约键 HEALTH_PROBE_MODEL 由前缀表
     * 覆盖。对应 Python {@code _EXACT_KEY_SECTIONS}。
     */
    private static final Map<String, Map.Entry<String, String>> EXACT_KEY_SECTIONS = Map.of(
            "llm_health_probe_model", Map.entry("observability", "health_probe_model"),
            "health_probe_model_timeout_ms", Map.entry("observability", "health_probe_model_timeout_ms"),
            "health_probe_model_retries", Map.entry("observability", "health_probe_model_retries"),
            "health_probe_model_soft", Map.entry("observability", "health_probe_model_soft"));

    /** 全部配置节名（F1/F7 精确节名与点号键归位的判定集）。 */
    private static final Set<String> SECTION_NAMES = Set.of(
            "llm", "llm_fast", "mcp", "checkpointer", "redis", "toolkit", "search",
            "doc_parse", "scheduler", "memory", "planner", "miner", "task_routing",
            "observability", "retention", "log_queue", "rate_limit", "idempotency",
            "task_queue", "run", "usage", "mysql_pool", "governance");

    static Map<String, Map<String, String>> liftLegacyFlatFields(Map<String, String> data) {
        // 有序：前缀匹配按声明顺序（llm_fast_ 先于 llm_）。
        List<Map.Entry<String, String>> prefixes = List.of(
                Map.entry("llm_fast_", "llm_fast"),
                Map.entry("llm_pricing_", "governance"),
                Map.entry("llm_tokenizer", "governance"),
                Map.entry("llm_output_reserve_tokens", "governance"),
                Map.entry("llm_context_safety_ratio", "governance"),
                Map.entry("llm_circuit_state_store", "governance"),
                Map.entry("llm_", "llm"),
                Map.entry("auth_", "governance"),
                Map.entry("pii_", "governance"),
                Map.entry("tool_policy_", "governance"),
                Map.entry("tool_result_trust_", "governance"),
                Map.entry("prompt_injection_", "governance"),
                Map.entry("tool_max_calls_", "governance"),
                Map.entry("tool_max_result_bytes", "governance"),
                Map.entry("tool_arg_repair_llm", "governance"),
                Map.entry("sandbox_", "governance"),
                Map.entry("audit_", "governance"),
                Map.entry("approval_", "governance"),
                Map.entry("budget_", "governance"),
                Map.entry("debug_replay_", "governance"),
                Map.entry("supervisor_", "governance"),
                Map.entry("mcp_", "mcp"),
                Map.entry("redis_", "redis"),
                Map.entry("checkpointer_", "checkpointer"),
                Map.entry("toolkit_", "toolkit"),
                Map.entry("tool_timeout_seconds", "toolkit"),
                Map.entry("tool_call_log_enabled", "toolkit"),
                Map.entry("tool_result_untrusted_marker", "toolkit"),
                Map.entry("tool_approval_mode", "toolkit"),
                Map.entry("tool_approval_timeout_seconds", "toolkit"),
                Map.entry("tool_result_spill_threshold", "toolkit"),
                Map.entry("tool_", "toolkit"),
                Map.entry("searxng_", "search"),
                Map.entry("search_", "search"),
                Map.entry("tavily_api_key", "search"),
                Map.entry("doc_parse_", "doc_parse"),
                Map.entry("memory_", "memory"),
                Map.entry("planner_", "planner"),
                Map.entry("miner_", "miner"),
                Map.entry("task_routing_", "task_routing"),
                Map.entry("scheduler_", "scheduler"),
                Map.entry("retention_", "retention"),
                Map.entry("log_queue_", "log_queue"),
                Map.entry("rate_limit_", "rate_limit"),
                Map.entry("idempotency_", "idempotency"),
                Map.entry("task_queue_", "task_queue"),
                Map.entry("run_", "run"),
                Map.entry("usage_", "usage"),
                Map.entry("mysql_pool_", "mysql_pool"),
                Map.entry("log_json", "observability"),
                Map.entry("health_probe_model", "observability"),
                Map.entry("metrics_token", "observability"),
                Map.entry("slow_request_threshold_seconds", "observability"),
                Map.entry("langsmith_tracing", "observability"),
                Map.entry("langsmith_api_key", "observability"));
        // TOOL_*/观测整键迁移到节内的新名字。
        Map<String, String> sectionInner = Map.ofEntries(
                Map.entry("tool_policy_mode", "policy_mode"),
                Map.entry("tool_policy_rules_json", "policy_rules_json"),
                Map.entry("tool_result_trust_mode", "trust_mode"),
                Map.entry("prompt_injection_mode", "injection_mode"),
                Map.entry("tool_max_calls_per_run", "max_calls_per_run"),
                Map.entry("tool_max_calls_per_minute", "max_calls_per_minute"),
                Map.entry("tool_max_result_bytes", "max_result_bytes"),
                Map.entry("tool_arg_repair_llm", "arg_repair_llm"),
                Map.entry("llm_pricing_json", "pricing_json"),
                Map.entry("llm_tokenizer", "tokenizer"),
                Map.entry("llm_output_reserve_tokens", "output_reserve_tokens"),
                Map.entry("llm_context_safety_ratio", "context_safety_ratio"),
                Map.entry("llm_circuit_state_store", "circuit_state_store"),
                Map.entry("debug_replay_enabled", "replay_enabled"),
                Map.entry("searxng_base_url", "searxng_base_url"),
                Map.entry("searxng_api_key", "searxng_api_key"),
                Map.entry("tool_timeout_seconds", "timeout_seconds"),
                Map.entry("tool_call_log_enabled", "call_log_enabled"),
                Map.entry("tool_result_untrusted_marker", "tool_result_untrusted_marker"),
                Map.entry("tool_result_spill_threshold", "tool_result_spill_threshold"),
                Map.entry("tool_approval_mode", "approval_mode"),
                Map.entry("tool_approval_timeout_seconds", "approval_timeout_seconds"),
                Map.entry("log_json", "log_json"),
                Map.entry("health_probe_model", "health_probe_model"),
                Map.entry("metrics_token", "metrics_token"),
                Map.entry("slow_request_threshold_seconds", "slow_request_threshold_seconds"),
                Map.entry("langsmith_tracing", "langsmith_tracing"),
                Map.entry("langsmith_api_key", "langsmith_api_key"),
                Map.entry("tavily_api_key", "tavily_api_key"),
                Map.entry("mysql_pool_min", "min_size"));
        Map<String, Map<String, String>> lifted = new LinkedHashMap<>();
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : data.entrySet()) {
            String key = e.getKey();
            String lower = key.toLowerCase(Locale.ROOT);
            // F7：点号键（"memory.enabled"）按节名归位。
            if (lower.contains(".")) {
                String[] parts = lower.split("\\.", 2);
                if (SECTION_NAMES.contains(parts[0])) {
                    lifted.computeIfAbsent(parts[0], k -> new LinkedHashMap<>())
                            .put(parts[1], e.getValue());
                    continue;
                }
            }
            // Java 既有根级限流键（#78）与 WP1 的 RATE_LIMIT_* 配置节并存：
            // RATE_LIMIT_PER_MINUTE 继续落根字段，其余 RATE_LIMIT_* 归节。
            if ("rate_limit_per_minute".equals(lower)) {
                out.put(lower, e.getValue());
                continue;
            }
            // F2：旧契约键精确路由（优先于 llm_ 前缀匹配）。
            Map.Entry<String, String> exact = EXACT_KEY_SECTIONS.get(lower);
            if (exact != null) {
                lifted.computeIfAbsent(exact.getKey(), k -> new LinkedHashMap<>())
                        .put(exact.getValue(), e.getValue());
                continue;
            }
            String matchedPrefix = "";
            String target = "";
            for (Map.Entry<String, String> p : prefixes) {
                if (lower.startsWith(p.getKey())) {
                    matchedPrefix = p.getKey();
                    target = p.getValue();
                    break;
                }
            }
            if (!matchedPrefix.isEmpty()) {
                String inner = sectionInner.containsKey(lower)
                        ? sectionInner.get(lower)
                        : lower.substring(matchedPrefix.length());
                lifted.computeIfAbsent(target, k -> new LinkedHashMap<>()).put(inner, e.getValue());
            } else {
                out.put(key, e.getValue());
            }
        }
        // 根级字段的 env/dotenv 键可能全大写（AGENT_MODULES）：归一小写。
        for (String key : List.of("agent_modules", "agent_module_packages", "cors_origins", "env",
                "agent_recursion_limit", "agent_handoff_max_per_run", "agent_tool_loop_threshold",
                "rate_limit_per_minute", "agent_run_concurrency", "agent_sse_timeout_seconds")) {
            String up = key.toUpperCase(Locale.ROOT);
            if (out.containsKey(up) && !out.containsKey(key)) {
                out.put(key, out.remove(up));
            }
        }
        if (!out.isEmpty()) {
            // 根级字段挂在 "" 伪节上：applyFlat 对每个节先做根级字段检查，
            // "" 又不匹配任何 switch 分支——与 Python 把 out 与 lifted 合并
            // 返回的语义一致（丢掉 out 会让 ENV/AGENT_MODULES 等静默失效）。
            lifted.computeIfAbsent("", k -> new LinkedHashMap<>()).putAll(out);
        }
        return lifted;
    }

    /** 把归位后的配置节写入实例。 */
    private static void applyFlat(Settings s, Map<String, Map<String, String>> lifted) {
        for (Map.Entry<String, Map<String, String>> e : lifted.entrySet()) {
            String section = e.getKey();
            Map<String, String> vals = e.getValue();
            // 根级平铺字段（AGENT_MODULES / ENV / AGENT_RECURSION_LIMIT / CORS_ORIGINS）
            if (vals.containsKey("agent_modules")) {
                s.agentModules = parseCsvOrJsonList(vals.get("agent_modules"), "agent_modules");
            }
            if (vals.containsKey("env")) {
                s.env = requireStr("env", vals.get("env"));
            }
            if (vals.containsKey("agent_recursion_limit")) {
                s.agentRecursionLimit = requireInt("agent_recursion_limit", vals.get("agent_recursion_limit"));
            }
            if (vals.containsKey("agent_handoff_max_per_run")) {
                int value = requireInt("agent_handoff_max_per_run", vals.get("agent_handoff_max_per_run"));
                if (value < 0) {
                    throw new SettingsError("AGENT_HANDOFF_MAX_PER_RUN must be >= 0, got %d".formatted(value));
                }
                s.agentHandoffMaxPerRun = value;
            }
            if (vals.containsKey("agent_tool_loop_threshold")) {
                int value = requireInt("agent_tool_loop_threshold", vals.get("agent_tool_loop_threshold"));
                if (value < 0) {
                    throw new SettingsError(
                            "AGENT_TOOL_LOOP_THRESHOLD must be >= 0 (0 = disabled), got %d".formatted(value));
                }
                s.agentToolLoopThreshold = value;
            }
            if (vals.containsKey("cors_origins")) {
                s.corsOrigins = parseCsvOrJsonList(vals.get("cors_origins"), "cors_origins");
            }
            if (vals.containsKey("rate_limit_per_minute")) {
                int value = requireInt("rate_limit_per_minute", vals.get("rate_limit_per_minute"));
                if (value < 0) {
                    throw new SettingsError("RATE_LIMIT_PER_MINUTE must be >= 0 (0 = unlimited), got %d".formatted(value));
                }
                s.rateLimitPerMinute = value;
            }
            if (vals.containsKey("agent_run_concurrency")) {
                int value = requireInt("agent_run_concurrency", vals.get("agent_run_concurrency"));
                if (value < 0) {
                    throw new SettingsError("AGENT_RUN_CONCURRENCY must be >= 0 (0 = unlimited), got %d".formatted(value));
                }
                s.agentRunConcurrency = value;
            }
            if (vals.containsKey("agent_sse_timeout_seconds")) {
                int value = requireInt("agent_sse_timeout_seconds", vals.get("agent_sse_timeout_seconds"));
                if (value < 0) {
                    throw new SettingsError("AGENT_SSE_TIMEOUT_SECONDS must be >= 0 (0 = disabled), got %d".formatted(value));
                }
                s.agentSseTimeoutSeconds = value;
            }
            switch (section) {
                case "llm" -> applyLlm(s, vals);
                case "llm_fast" -> applyLlmFast(s, vals);
                case "checkpointer" -> applyCheckpointer(s, vals);
                case "toolkit" -> applyToolkit(s, vals);
                case "search" -> applySearch(s, vals);
                case "doc_parse" -> applyDocParse(s, vals);
                case "memory" -> applyMemory(s, vals);
                case "planner" -> applyPlanner(s, vals);
                case "miner" -> applyMiner(s, vals);
                case "task_routing" -> applyTaskRouting(s, vals);
                case "scheduler" -> applyScheduler(s, vals);
                case "retention" -> applyRetention(s, vals);
                case "observability" -> applyObservability(s, vals);
                case "log_queue" -> applyLogQueue(s, vals);
                case "rate_limit" -> applyRateLimit(s, vals);
                case "idempotency" -> applyIdempotency(s, vals);
                case "task_queue" -> applyTaskQueue(s, vals);
                case "run" -> applyRun(s, vals);
                case "usage" -> applyUsage(s, vals);
                case "mysql_pool" -> applyMysqlPool(s, vals);
                case "mcp" -> applyMcp(s, vals);
                case "redis" -> applyRedis(s, vals);
                case "governance" -> applyGovernance(s, vals);
                default -> { /* 未知节忽略（extra=ignore） */ }
            }
        }
    }

    private static String requireStr(String field, String value) {
        return value == null ? "" : value;
    }

    private static int requireInt(String field, String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException ex) {
            throw new SettingsError("%s must be an integer, got '%s'".formatted(field, value));
        }
    }

    private static double requireFloat(String field, String value) {
        double parsed;
        try {
            parsed = Double.parseDouble(value.trim());
        } catch (NumberFormatException ex) {
            throw new SettingsError("%s must be a number, got '%s'".formatted(field, value));
        }
        // F4：inf/nan 不是合法配置值（时长类字段会被配成"永不超时"）。
        if (!Double.isFinite(parsed)) {
            throw new SettingsError("%s must be a finite number, got '%s'".formatted(field, value));
        }
        return parsed;
    }

    private static boolean requireBool(String field, String value) {
        String v = value.trim().toLowerCase(Locale.ROOT);
        return switch (v) {
            case "y", "yes", "t", "true", "on", "1" -> true;
            case "n", "no", "f", "false", "off", "0" -> false;
            default -> throw new SettingsError("%s must be a boolean, got '%s'".formatted(field, value));
        };
    }

    /**
     * 把列表类型的字段从其友好的字符串形式解析出来：接受逗号形式
     * （{@code "chat,writer"}）和 JSON 数组（{@code '["chat","writer"]'}）。
     * 空输入 -&gt; 空列表。对应 Python 侧 {@code _parse_csv_or_json_list}。
     */
    public static List<String> parseCsvOrJsonList(String value, String fieldName) {
        if (value == null) {
            return List.of();
        }
        String text = value.strip();
        if (text.isEmpty()) {
            return List.of();
        }
        if (text.startsWith("[")) {
            // 轻量 JSON 数组解析（元素为字符串），避免在此处引入完整 Jackson。
            List<String> names = new ArrayList<>();
            String body = text.strip();
            if (!body.endsWith("]")) {
                throw new SettingsError(
                        "%s starts with '[' so it is parsed as a JSON array, but the array is invalid: '%s'"
                                .formatted(fieldName, text));
            }
            String inner = body.substring(1, body.length() - 1);
            for (String item : splitJsonStrings(inner)) {
                String stripped = item.strip();
                if (stripped.length() >= 2 && stripped.startsWith("\"") && stripped.endsWith("\"")) {
                    String unquoted = stripped.substring(1, stripped.length() - 1)
                            .replace("\\\"", "\"").replace("\\\\", "\\");
                    if (!unquoted.strip().isEmpty()) {
                        names.add(unquoted.strip());
                    }
                } else {
                    throw new SettingsError(
                            "%s JSON array must be a list of strings: '%s'".formatted(fieldName, text));
                }
            }
            return List.copyOf(names);
        }
        List<String> parts = new ArrayList<>();
        for (String part : text.split(",")) {
            if (!part.strip().isEmpty()) {
                parts.add(part.strip());
            }
        }
        return List.copyOf(parts);
    }

    /** 按逗号拆分（容忍 JSON 内的引号与转义——仅覆盖列表字段的受控场景）。 */
    private static List<String> splitJsonStrings(String inner) {
        List<String> items = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (escaped) {
                cur.append('\\').append(c);
                escaped = false;
                continue;
            }
            if (c == '\\' && inString) {
                cur.append(c);
                escaped = true;
                continue;
            }
            if (c == '"') {
                inString = !inString;
            }
            if (c == ',' && !inString) {
                items.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (!cur.isEmpty() || !inner.isBlank()) {
            items.add(cur.toString());
        }
        return items;
    }

    // ── 各节应用（含逐字段校验，错误文案与 Python 侧一致） ──────────────

    private static void applyLlm(Settings s, Map<String, String> v) {
        LlmSettings t = s.llm;
        if (v.containsKey("provider")) {
            String value = v.get("provider");
            if (!KNOWN_PROVIDERS.contains(value)) {
                throw new SettingsError("unknown LLM_PROVIDER '%s'; expected one of %s"
                        .formatted(value, sorted(KNOWN_PROVIDERS)));
            }
            t.provider = value;
        }
        if (v.containsKey("api_key")) t.apiKey = Secret.of(v.get("api_key"));
        if (v.containsKey("base_url")) t.baseUrl = normalizeBaseUrl(v.get("base_url"), "LLM_BASE_URL");
        if (v.containsKey("model")) t.model = v.get("model");
        if (v.containsKey("request_timeout_seconds")) {
            double value = requireFloat("request_timeout_seconds", v.get("request_timeout_seconds"));
            if (!(value > 0)) {
                throw new SettingsError("LLM_REQUEST_TIMEOUT_SECONDS must be finite and > 0");
            }
            t.mainTimeoutSeconds = value;
        }
        if (v.containsKey("main_timeout")) {
            double value = requireFloat("main_timeout", v.get("main_timeout"));
            if (!(value > 0)) {
                throw new SettingsError("LLM_MAIN_TIMEOUT must be > 0, got %s".formatted(value));
            }
            t.mainTimeoutSeconds = value;
        }
        if (v.containsKey("main_retries")) {
            int value = requireInt("main_retries", v.get("main_retries"));
            if (value < 0) {
                throw new SettingsError("LLM_MAIN_RETRIES must be >= 0, got %d".formatted(value));
            }
            t.mainRetries = value;
        }
        if (v.containsKey("main_concurrency")) {
            int value = requireInt("main_concurrency", v.get("main_concurrency"));
            if (value < 1) {
                throw new SettingsError("LLM_MAIN_CONCURRENCY must be >= 1, got %d".formatted(value));
            }
            t.mainConcurrency = value;
        }
        if (v.containsKey("max_concurrency")) {
            int value = requireInt("max_concurrency", v.get("max_concurrency"));
            if (value < 1) {
                throw new SettingsError("LLM_MAX_CONCURRENCY must be >= 1, got %d".formatted(value));
            }
            t.maxConcurrency = value;
        }
        if (v.containsKey("max_context_tokens")) {
            int value = requireInt("max_context_tokens", v.get("max_context_tokens"));
            if (value < 0) {
                throw new SettingsError("LLM_MAX_CONTEXT_TOKENS must be >= 0 (0 = unset), got %d".formatted(value));
            }
            t.maxContextTokens = value;
        }
        if (v.containsKey("token_factor")) {
            double value = requireFloat("token_factor", v.get("token_factor"));
            if (!(value > 0 && value <= 10)) {
                throw new SettingsError("LLM_TOKEN_FACTOR must be in (0, 10], got %s".formatted(value));
            }
            t.tokenFactor = value;
        }
        if (v.containsKey("fallbacks")) {
            t.fallbacks = parseFallbacks(v.get("fallbacks"));
        }
        if (v.containsKey("circuit_failure_threshold")) {
            int value = requireInt("circuit_failure_threshold", v.get("circuit_failure_threshold"));
            if (value < 0) {
                throw new SettingsError("LLM_CIRCUIT_FAILURE_THRESHOLD must be >= 0 (0 = disabled), got %d".formatted(value));
            }
            t.circuitFailureThreshold = value;
        }
        if (v.containsKey("circuit_cooldown_seconds")) {
            double value = requireFloat("circuit_cooldown_seconds", v.get("circuit_cooldown_seconds"));
            if (!(value >= 0)) {
                throw new SettingsError("LLM_CIRCUIT_COOLDOWN_SECONDS must be >= 0 (0 = no cooldown wait), got %s".formatted(value));
            }
            t.circuitCooldownSeconds = (long) value;
        }
        if (v.containsKey("stream_idle_seconds")) {
            double value = requireFloat("stream_idle_seconds", v.get("stream_idle_seconds"));
            if (!(value >= 0)) {
                throw new SettingsError("LLM_STREAM_IDLE_SECONDS must be >= 0 (0 = disabled), got %s".formatted(value));
            }
            t.streamIdleSeconds = value;
        }
    }

    /**
     * LLM_FALLBACKS 解析（#71）：JSON 数组 [{base_url, api_key, model,
     * max_context_tokens?}]。model/base_url 必填，max_context_tokens 缺省 0；
     * api_key 可省（构建期回落主力 key）。非数组/元素缺关键字段 fail-fast。
     */
    private static List<LlmFallbackSpec> parseFallbacks(String raw) {
        String text = raw == null ? "" : raw.strip();
        if (text.isEmpty()) {
            return List.of();
        }
        com.fasterxml.jackson.databind.JsonNode array;
        try {
            array = new com.fasterxml.jackson.databind.ObjectMapper().readTree(text);
        } catch (Exception e) {
            throw new SettingsError("LLM_FALLBACKS must be a JSON array of {base_url, model[, api_key, max_context_tokens]}: "
                    + e.getMessage());
        }
        if (!array.isArray()) {
            throw new SettingsError("LLM_FALLBACKS must be a JSON array, got: " + text);
        }
        List<LlmFallbackSpec> specs = new ArrayList<>();
        for (int i = 0; i < array.size(); i++) {
            com.fasterxml.jackson.databind.JsonNode item = array.get(i);
            if (!item.isObject()) {
                throw new SettingsError("LLM_FALLBACKS[" + i + "] must be an object");
            }
            String model = item.path("model").asText("").strip();
            String baseUrl = item.path("base_url").asText("").strip();
            if (model.isEmpty() || baseUrl.isEmpty()) {
                throw new SettingsError("LLM_FALLBACKS[" + i + "] requires non-empty 'model' and 'base_url'");
            }
            String apiKey = item.path("api_key").asText("");
            int window = item.path("max_context_tokens").asInt(0);
            if (window < 0) {
                throw new SettingsError("LLM_FALLBACKS[" + i + "].max_context_tokens must be >= 0, got %d".formatted(window));
            }
            specs.add(new LlmFallbackSpec(baseUrl, Secret.of(apiKey), model, window));
        }
        return List.copyOf(specs);
    }

    private static void applyLlmFast(Settings s, Map<String, String> v) {
        LlmFastSettings t = s.llmFast;
        if (v.containsKey("api_key")) t.apiKey = Secret.of(v.get("api_key"));
        if (v.containsKey("base_url")) t.baseUrl = normalizeBaseUrl(v.get("base_url"), "LLM_FAST_BASE_URL");
        if (v.containsKey("model")) t.model = v.get("model");
        if (v.containsKey("concurrency")) {
            int value = requireInt("concurrency", v.get("concurrency"));
            if (value < 1) {
                throw new SettingsError("LLM_FAST_CONCURRENCY must be >= 1, got %d".formatted(value));
            }
            t.concurrency = value;
        }
        if (v.containsKey("max_context_tokens")) {
            int value = requireInt("max_context_tokens", v.get("max_context_tokens"));
            if (value < 0) {
                throw new SettingsError("LLM_FAST_MAX_CONTEXT_TOKENS must be >= 0 (0 = unset), got %d".formatted(value));
            }
            t.maxContextTokens = value;
        }
        if (v.containsKey("token_factor")) {
            double value = requireFloat("token_factor", v.get("token_factor"));
            if (!(value > 0 && value <= 10)) {
                throw new SettingsError("LLM_FAST_TOKEN_FACTOR must be in (0, 10], got %s".formatted(value));
            }
            t.tokenFactor = value;
        }
    }

    /**
     * base_url 规范化（#110）：trim + 去尾斜杠；已知 provider 的 host 缺
     * {@code /v1} 时告警——langchain4j 的 OpenAI 兼容客户端按 baseUrl 原样
     * 拼路径，缺 /v1 的笔误常见表现为运行期 404，启动期提示一次排障减负。
     * 只提示不改值（自定义网关的路径形态不可枚举，不自动补 /v1）。
     */
    private static String normalizeBaseUrl(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return raw;
        }
        String v = raw.strip();
        while (v.endsWith("/")) {
            v = v.substring(0, v.length() - 1);
        }
        try {
            String host = URI.create(v).getHost();
            if (host != null && KNOWN_OPENAI_HOSTS.contains(host) && !v.endsWith("/v1")) {
                LOG.warn("{} 缺 /v1（{}）：OpenAI 兼容客户端按 baseUrl 原样拼接，"
                        + "缺 /v1 常见表现为运行期 404", field, v);
            }
        } catch (IllegalArgumentException ignored) {
            // 非法 URL 不在这里做第二套校验——由探活/首次调用报错。
        }
        return v;
    }

    private static void applyCheckpointer(Settings s, Map<String, String> v) {
        CheckpointerSettings t = s.checkpointer;
        if (v.containsKey("backend")) {
            String value = v.get("backend");
            if (!KNOWN_CHECKPOINTER_BACKENDS.contains(value)) {
                if ("sqlite".equals(value)) {
                    // 用户 .env 里留着旧值时的迁移指引（ADR-016，Breaking）。
                    throw new SettingsError(
                            "CHECKPOINTER_BACKEND='sqlite' was removed in ADR-016; "
                                    + "set CHECKPOINTER_BACKEND=mysql and configure CHECKPOINTER_MYSQL_*, "
                                    + "see docs/deployment.md (existing SQLite data is not migrated)");
                }
                throw new SettingsError("unknown CHECKPOINTER_BACKEND '%s'; expected one of %s"
                        .formatted(value, sorted(KNOWN_CHECKPOINTER_BACKENDS)));
            }
            t.backend = value;
        }
        if (v.containsKey("mysql_host")) t.mysqlHost = v.get("mysql_host");
        if (v.containsKey("mysql_port")) t.mysqlPort = requireInt("mysql_port", v.get("mysql_port"));
        if (v.containsKey("mysql_user")) t.mysqlUser = v.get("mysql_user");
        if (v.containsKey("mysql_password")) t.mysqlPassword = Secret.of(v.get("mysql_password"));
        if (v.containsKey("mysql_database")) t.mysqlDatabase = v.get("mysql_database");
    }

    /** Redis 节（ADR-012）：字段校验对齐 Python RedisSettings 的 validators。 */
    private static void applyRedis(Settings s, Map<String, String> v) {
        RedisSettings t = s.redis;
        if (v.containsKey("enabled")) t.enabled = requireBool("enabled", v.get("enabled"));
        if (v.containsKey("url")) {
            String value = v.get("url");
            String scheme = value.contains("://")
                    ? value.split("://", 2)[0].toLowerCase(Locale.ROOT) : "";
            if (!KNOWN_REDIS_URL_SCHEMES.contains(scheme)) {
                throw new SettingsError("REDIS_URL must start with one of %s://, got '%s'"
                        .formatted(sorted(KNOWN_REDIS_URL_SCHEMES), value));
            }
            t.url = value;
        }
        if (v.containsKey("password")) t.password = Secret.of(v.get("password"));
        if (v.containsKey("socket_timeout_seconds")) {
            double value = requireFloat("socket_timeout_seconds", v.get("socket_timeout_seconds"));
            if (!(value > 0)) {
                throw new SettingsError("REDIS_SOCKET_TIMEOUT_SECONDS must be > 0, got %s".formatted(value));
            }
            t.socketTimeoutSeconds = value;
        }
        if (v.containsKey("pool_max_connections")) {
            int value = requireInt("pool_max_connections", v.get("pool_max_connections"));
            if (value < 1) {
                throw new SettingsError("REDIS_POOL_MAX_CONNECTIONS must be >= 1, got %d".formatted(value));
            }
            t.poolMaxConnections = value;
        }
        if (v.containsKey("key_prefix")) {
            String value = v.get("key_prefix");
            if (value.strip().isEmpty()) {
                throw new SettingsError("REDIS_KEY_PREFIX must be a non-empty string");
            }
            t.keyPrefix = value;
        }
        if (v.containsKey("lock_ttl_seconds")) {
            int value = requireInt("lock_ttl_seconds", v.get("lock_ttl_seconds"));
            if (value < 1) {
                throw new SettingsError("REDIS_LOCK_TTL_SECONDS must be >= 1, got %d".formatted(value));
            }
            t.lockTtlSeconds = value;
        }
        if (v.containsKey("lock_acquire_timeout_seconds")) {
            double value = requireFloat("lock_acquire_timeout_seconds", v.get("lock_acquire_timeout_seconds"));
            if (!(value > 0)) {
                throw new SettingsError("REDIS_LOCK_ACQUIRE_TIMEOUT_SECONDS must be > 0, got %s".formatted(value));
            }
            t.lockAcquireTimeoutSeconds = value;
        }
        if (v.containsKey("snapshot_ttl_seconds")) {
            int value = requireInt("snapshot_ttl_seconds", v.get("snapshot_ttl_seconds"));
            if (value < 1) {
                throw new SettingsError("REDIS_SNAPSHOT_TTL_SECONDS must be >= 1, got %d".formatted(value));
            }
            t.snapshotTtlSeconds = value;
        }
    }

    private static void applyToolkit(Settings s, Map<String, String> v) {
        ToolkitSettings t = s.toolkit;
        if (v.containsKey("enabled")) {
            t.enabled = parseCsvOrJsonList(v.get("enabled"), "TOOLKIT_ENABLED");
        }
        if (v.containsKey("approval_mode")) {
            String value = v.get("approval_mode").trim();
            if (!value.equalsIgnoreCase("off")) {
                for (String name : value.split(",")) {
                    if (name.strip().isEmpty()) {
                        throw new SettingsError(
                                "TOOL_APPROVAL_MODE 名单含空条目：'%s'".formatted(value));
                    }
                }
            }
            t.toolApprovalMode = value;
        }
        if (v.containsKey("approval_timeout_seconds")) {
            long value = requireInt("approval_timeout_seconds", v.get("approval_timeout_seconds"));
            if (value < 0) {
                throw new SettingsError("TOOL_APPROVAL_TIMEOUT_SECONDS must be >= 0, got %d".formatted(value));
            }
            t.toolApprovalTimeoutSeconds = value;
        }
        if (v.containsKey("timeout_seconds")) {
            double value = requireFloat("timeout_seconds", v.get("timeout_seconds"));
            // 非正数会让工具池立即超时；NaN 的所有比较都是 False，用 !(value > 0) 一并拒绝。
            if (!(value > 0)) {
                throw new SettingsError("TOOL_TIMEOUT_SECONDS must be > 0, got %s".formatted(value));
            }
            t.timeoutSeconds = value;
        }
        if (v.containsKey("call_log_enabled")) t.callLogEnabled = requireBool("call_log_enabled", v.get("call_log_enabled"));
        if (v.containsKey("tool_result_untrusted_marker")) {
            t.toolResultUntrustedMarker = requireBool("tool_result_untrusted_marker",
                    v.get("tool_result_untrusted_marker"));
        }
        if (v.containsKey("tool_result_spill_threshold")) {
            int value = requireInt("tool_result_spill_threshold", v.get("tool_result_spill_threshold"));
            if (value < 0) {
                throw new SettingsError("TOOL_RESULT_SPILL_THRESHOLD must be >= 0 (0 = disabled), got %d"
                        .formatted(value));
            }
            t.toolResultSpillThreshold = value;
        }
        if (v.containsKey("retry_enabled")) t.retryEnabled = requireBool("retry_enabled", v.get("retry_enabled"));
        if (v.containsKey("retry_max_attempts")) {
            int value = requireInt("retry_max_attempts", v.get("retry_max_attempts"));
            if (value < 1) throw new SettingsError("TOOL_RETRY_MAX_ATTEMPTS must be >= 1, got %d".formatted(value));
            t.retryMaxAttempts = value;
        }
        if (v.containsKey("retry_backoff_base_seconds")) {
            double value = requireFloat("retry_backoff_base_seconds", v.get("retry_backoff_base_seconds"));
            if (!(value > 0)) throw new SettingsError("TOOL_RETRY_BACKOFF_BASE_SECONDS must be > 0, got %s".formatted(value));
            t.retryBackoffBaseSeconds = value;
        }
        if (v.containsKey("retry_backoff_cap_seconds")) {
            double value = requireFloat("retry_backoff_cap_seconds", v.get("retry_backoff_cap_seconds"));
            if (!(value > 0)) throw new SettingsError("TOOL_RETRY_BACKOFF_CAP_SECONDS must be > 0, got %s".formatted(value));
            t.retryBackoffCapSeconds = value;
        }
        if (v.containsKey("retry_on_timeout")) t.retryOnTimeout = requireBool("retry_on_timeout", v.get("retry_on_timeout"));
        if (v.containsKey("blacklist_threshold")) {
            t.blacklistThreshold = requireInt("blacklist_threshold", v.get("blacklist_threshold"));
        }
        if (v.containsKey("blacklist_cooldown_seconds")) {
            double value = requireFloat("blacklist_cooldown_seconds", v.get("blacklist_cooldown_seconds"));
            if (value < 0) throw new SettingsError("TOOL_BLACKLIST_COOLDOWN_SECONDS must be >= 0, got %s".formatted(value));
            t.blacklistCooldownSeconds = value;
        }
        if (v.containsKey("blacklist_max_cooldown_seconds")) {
            double value = requireFloat("blacklist_max_cooldown_seconds", v.get("blacklist_max_cooldown_seconds"));
            if (value < 0) throw new SettingsError("TOOL_BLACKLIST_MAX_COOLDOWN_SECONDS must be >= 0, got %s".formatted(value));
            t.blacklistMaxCooldownSeconds = value;
        }
        if (v.containsKey("global_failure_window_seconds")) {
            double value = requireFloat("global_failure_window_seconds", v.get("global_failure_window_seconds"));
            if (!(value > 0)) throw new SettingsError("TOOL_GLOBAL_FAILURE_WINDOW_SECONDS must be > 0, got %s".formatted(value));
            t.globalFailureWindowSeconds = value;
        }
        if (v.containsKey("global_failure_budget")) {
            t.globalFailureBudget = requireInt("global_failure_budget", v.get("global_failure_budget"));
        }
        if (v.containsKey("arg_repair_max_attempts")) {
            int value = requireInt("arg_repair_max_attempts", v.get("arg_repair_max_attempts"));
            if (value < 1) throw new SettingsError("TOOL_ARG_REPAIR_MAX_ATTEMPTS must be >= 1, got %d".formatted(value));
            t.argRepairMaxAttempts = value;
        }
        if (v.containsKey("routing_enabled")) t.routingEnabled = requireBool("routing_enabled", v.get("routing_enabled"));
        if (v.containsKey("routing_top_k")) {
            int value = requireInt("routing_top_k", v.get("routing_top_k"));
            if (value < 1) throw new SettingsError("TOOL_ROUTING_TOP_K must be >= 1, got %d".formatted(value));
            t.routingTopK = value;
        }
        if (v.containsKey("routing_recent_rounds")) {
            int value = requireInt("routing_recent_rounds", v.get("routing_recent_rounds"));
            if (value < 0) throw new SettingsError("TOOL_ROUTING_RECENT_ROUNDS must be >= 0, got %d".formatted(value));
            t.routingRecentRounds = value;
        }
        if (v.containsKey("fewshot_enabled")) t.fewshotEnabled = requireBool("fewshot_enabled", v.get("fewshot_enabled"));
        if (v.containsKey("fewshot_top_n")) {
            int value = requireInt("fewshot_top_n", v.get("fewshot_top_n"));
            if (value < 1) throw new SettingsError("TOOL_FEWSHOT_TOP_N must be >= 1, got %d".formatted(value));
            t.fewshotTopN = value;
        }
        if (v.containsKey("fewshot_min_score")) {
            double value = requireFloat("fewshot_min_score", v.get("fewshot_min_score"));
            if (!(value >= 0.0 && value <= 1.0)) throw new SettingsError("TOOL_FEWSHOT_MIN_SCORE must be in [0, 1], got %s".formatted(value));
            t.fewshotMinScore = value;
        }
        if (v.containsKey("fewshot_path")) t.fewshotPath = v.get("fewshot_path").trim();
    }

    private static void applySearch(Settings s, Map<String, String> v) {
        SearchSettings t = s.search;
        if (v.containsKey("engine_priority")) {
            String value = v.get("engine_priority");
            List<String> engines = new ArrayList<>();
            for (String part : value.split(",")) {
                String p = part.strip().toLowerCase(Locale.ROOT);
                if (!p.isEmpty()) engines.add(p);
            }
            if (engines.isEmpty()) {
                throw new SettingsError("SEARCH_ENGINE_PRIORITY must name at least one engine");
            }
            List<String> unknown = engines.stream().filter(e -> !KNOWN_SEARCH_ENGINES.contains(e)).toList();
            if (!unknown.isEmpty()) {
                throw new SettingsError("unknown SEARCH_ENGINE_PRIORITY entries %s; expected subset of %s"
                        .formatted(unknown, sorted(KNOWN_SEARCH_ENGINES))
                        + "（duckduckgo 等 ddgs 引擎仅 Python 侧可用：pip install 'agent-base[search]'）");
            }
            t.enginePriority = value;
        }
        if (v.containsKey("tavily_api_key")) t.tavilyApiKey = Secret.of(v.get("tavily_api_key"));
        if (v.containsKey("low_quality_url_patterns")) {
            t.lowQualityUrlPatterns = v.get("low_quality_url_patterns");
        }
        if (v.containsKey("low_quality_title_patterns")) {
            t.lowQualityTitlePatterns = v.get("low_quality_title_patterns");
        }
        if (v.containsKey("rerank_enabled")) {
            t.rerankEnabled = requireBool("rerank_enabled", v.get("rerank_enabled"));
        }
        if (v.containsKey("rerank_pool")) {
            int value = requireInt("rerank_pool", v.get("rerank_pool"));
            if (value < 2) {
                throw new SettingsError("SEARCH_RERANK_POOL must be >= 2, got %d".formatted(value));
            }
            t.rerankPool = value;
        }
        if (v.containsKey("query_rewrite_enabled")) {
            t.queryRewriteEnabled = requireBool("query_rewrite_enabled", v.get("query_rewrite_enabled"));
        }
        if (v.containsKey("query_rewrite_variants")) {
            int value = requireInt("query_rewrite_variants", v.get("query_rewrite_variants"));
            if (value < 1 || value > 4) {
                throw new SettingsError("SEARCH_QUERY_REWRITE_VARIANTS must be in [1, 4], got %d".formatted(value));
            }
            t.queryRewriteVariants = value;
        }
        if (v.containsKey("timeout_seconds")) {
            double value = requireFloat("timeout_seconds", v.get("timeout_seconds"));
            if (!(value > 0)) {
                throw new SettingsError("timeout_seconds must be > 0, got %s".formatted(value));
            }
            t.timeoutSeconds = value;
        }
        if (v.containsKey("cache_ttl_seconds")) {
            double value = requireFloat("cache_ttl_seconds", v.get("cache_ttl_seconds"));
            if (!(value > 0)) {
                throw new SettingsError("cache_ttl_seconds must be > 0, got %s".formatted(value));
            }
            t.cacheTtlSeconds = value;
        }
        if (v.containsKey("searxng_base_url")) t.searxngBaseUrl = v.get("searxng_base_url");
        if (v.containsKey("searxng_api_key")) t.searxngApiKey = v.get("searxng_api_key");
        if (v.containsKey("ddgs_backend")) {
            // 幽灵配置收口（#104←#132/#276）：Java 侧无 ddgs 引擎，该键是
            // Python 专属——不再解析成死字段，WARN 提示即可（Python 部署
            // 带着这个键合法，不能报错）。
            LOG.warn("SEARCH_DDGS_BACKEND 是 Python 侧（ddgs 引擎）专属配置，"
                    + "Java 侧只实现 tavily，该键被忽略；Java 侧搜索引擎清单见 "
                    + "SEARCH_ENGINE_PRIORITY（tavily）");
        }
    }

    private static void applyGovernance(Settings s, Map<String, String> v) {
        GovernanceSettings g = s.governance;
        if (v.containsKey("mode")) g.authMode = requireStr("auth_mode", v.get("mode"));
        if (v.containsKey("api_keys")) g.apiKeysJson = requireStr("api_keys", v.get("api_keys"));
        if (v.containsKey("jwt_jwks_url")) g.jwtJwksUrl = requireStr("jwt_jwks_url", v.get("jwt_jwks_url"));
        if (v.containsKey("jwt_issuer")) g.jwtIssuer = requireStr("jwt_issuer", v.get("jwt_issuer"));
        if (v.containsKey("jwt_audience")) g.jwtAudience = requireStr("jwt_audience", v.get("jwt_audience"));
        if (v.containsKey("jwt_secret")) g.jwtSecret = requireStr("jwt_secret", v.get("jwt_secret"));
        if (v.containsKey("role_permissions_json")) g.rolePermissionsJson = requireStr("role_permissions_json", v.get("role_permissions_json"));
        if (v.containsKey("tenant_default")) g.tenantDefault = requireStr("tenant_default", v.get("tenant_default"));
        if (v.containsKey("redaction_mode")) g.piiRedactionMode = requireStr("pii_redaction_mode", v.get("redaction_mode"));
        if (v.containsKey("policy_mode")) g.toolPolicyMode = requireStr("tool_policy_mode", v.get("policy_mode"));
        if (v.containsKey("policy_rules_json")) g.toolPolicyRulesJson = requireStr("tool_policy_rules_json", v.get("policy_rules_json"));
        if (v.containsKey("trust_mode")) g.toolTrustMode = requireStr("tool_trust_mode", v.get("trust_mode"));
        if (v.containsKey("injection_mode")) g.promptInjectionMode = requireStr("prompt_injection_mode", v.get("injection_mode"));
        if (v.containsKey("max_calls_per_run")) g.toolMaxCallsPerRun = requireInt("tool_max_calls_per_run", v.get("max_calls_per_run"));
        if (v.containsKey("max_calls_per_minute")) g.toolMaxCallsPerMinute = requireInt("tool_max_calls_per_minute", v.get("max_calls_per_minute"));
        if (v.containsKey("max_result_bytes")) g.toolMaxResultBytes = requireInt("tool_max_result_bytes", v.get("max_result_bytes"));
        if (v.containsKey("provider")) g.sandboxProvider = requireStr("sandbox_provider", v.get("provider"));
        if (v.containsKey("docker_image")) g.sandboxDockerImage = requireStr("sandbox_docker_image", v.get("docker_image"));
        if (v.containsKey("timeout_seconds")) g.sandboxTimeoutSeconds = requireFloat("sandbox_timeout_seconds", v.get("timeout_seconds"));
        if (v.containsKey("memory_mb")) g.sandboxMemoryMb = requireInt("sandbox_memory_mb", v.get("memory_mb"));
        if (v.containsKey("cpus")) g.sandboxCpus = requireFloat("sandbox_cpus", v.get("cpus"));
        if (v.containsKey("network")) g.sandboxNetwork = requireBool("sandbox_network", v.get("network"));
        if (v.containsKey("enabled")) g.auditEnabled = requireBool("audit_enabled", v.get("enabled"));
        if (v.containsKey("retention_days")) g.auditRetentionDays = requireInt("audit_retention_days", v.get("retention_days"));
        if (v.containsKey("ttl_seconds")) g.approvalTtlSeconds = requireInt("approval_ttl_seconds", v.get("ttl_seconds"));
        if (v.containsKey("enforcement")) g.budgetEnforcement = requireStr("budget_enforcement", v.get("enforcement"));
        if (v.containsKey("default_period")) g.budgetDefaultPeriod = requireStr("budget_default_period", v.get("default_period"));
        if (v.containsKey("default_limit_usd")) g.budgetDefaultLimitUsd = requireFloat("budget_default_limit_usd", v.get("default_limit_usd"));
        if (v.containsKey("reservation_ttl_seconds")) g.budgetReservationTtlSeconds = requireInt("budget_reservation_ttl_seconds", v.get("reservation_ttl_seconds"));
        if (v.containsKey("pricing_json")) g.llmPricingJson = requireStr("llm_pricing_json", v.get("pricing_json"));
        if (v.containsKey("tokenizer")) g.llmTokenizer = requireStr("llm_tokenizer", v.get("tokenizer"));
        if (v.containsKey("output_reserve_tokens")) g.llmOutputReserveTokens = requireInt("llm_output_reserve_tokens", v.get("output_reserve_tokens"));
        if (v.containsKey("context_safety_ratio")) g.llmContextSafetyRatio = requireFloat("llm_context_safety_ratio", v.get("context_safety_ratio"));
        if (v.containsKey("circuit_state_store")) g.llmCircuitStateStore = requireStr("llm_circuit_state_store", v.get("circuit_state_store"));
        if (v.containsKey("replay_enabled")) g.debugReplayEnabled = requireBool("debug_replay_enabled", v.get("replay_enabled"));
        if (v.containsKey("durable_subagents")) g.supervisorDurableSubagents = requireBool("supervisor_durable_subagents", v.get("durable_subagents"));
        if (v.containsKey("max_parallel_subagents")) g.supervisorMaxParallelSubagents = requireInt("supervisor_max_parallel_subagents", v.get("max_parallel_subagents"));
        if (v.containsKey("agent_timeout_seconds")) g.supervisorAgentTimeoutSeconds = requireInt("supervisor_agent_timeout_seconds", v.get("agent_timeout_seconds"));
        if (v.containsKey("arg_repair_llm")) g.toolArgRepairLlm = requireBool("tool_arg_repair_llm", v.get("arg_repair_llm"));
    }

    private static void applyDocParse(Settings s, Map<String, String> v) {
        DocParseSettings t = s.docParse;
        if (v.containsKey("max_input_bytes")) {
            int value = requireInt("max_input_bytes", v.get("max_input_bytes"));
            if (value <= 0) {
                throw new SettingsError("max_input_bytes must be > 0, got %d".formatted(value));
            }
            t.maxInputBytes = value;
        }
        if (v.containsKey("max_output_chars")) {
            int value = requireInt("max_output_chars", v.get("max_output_chars"));
            if (value <= 0) {
                throw new SettingsError("max_output_chars must be > 0, got %d".formatted(value));
            }
            t.maxOutputChars = value;
        }
    }

    private static void applyMemory(Settings s, Map<String, String> v) {
        MemorySettings t = s.memory;
        if (v.containsKey("enabled")) t.enabled = requireBool("enabled", v.get("enabled"));
        if (v.containsKey("embedding_enabled")) t.embeddingEnabled = requireBool("embedding_enabled", v.get("embedding_enabled"));
        if (v.containsKey("embedding_base_url")) t.embeddingBaseUrl = v.get("embedding_base_url");
        if (v.containsKey("embedding_api_key")) t.embeddingApiKey = Secret.of(v.get("embedding_api_key"));
        if (v.containsKey("embedding_model")) t.embeddingModel = v.get("embedding_model");
        if (v.containsKey("embedding_dims")) {
            int value = requireInt("embedding_dims", v.get("embedding_dims"));
            if (value <= 0) throw new SettingsError("embedding_dims must be > 0, got %d".formatted(value));
            t.embeddingDims = value;
        }
        if (v.containsKey("embedding_batch_size")) {
            int value = requireInt("embedding_batch_size", v.get("embedding_batch_size"));
            if (value <= 0) throw new SettingsError("embedding_batch_size must be > 0, got %d".formatted(value));
            t.embeddingBatchSize = value;
        }
        if (v.containsKey("embedding_timeout_seconds")) {
            double value = requireFloat("embedding_timeout_seconds", v.get("embedding_timeout_seconds"));
            if (!(value > 0)) throw new SettingsError("embedding_timeout_seconds must be > 0, got %s".formatted(value));
            t.embeddingTimeoutSeconds = value;
        }
        if (v.containsKey("embedding_cache_size")) {
            int value = requireInt("embedding_cache_size", v.get("embedding_cache_size"));
            if (value < 0) throw new SettingsError("MEMORY_EMBEDDING_CACHE_SIZE must be >= 0, got %d".formatted(value));
            t.embeddingCacheSize = value;
        }
        if (v.containsKey("recall_top_k")) {
            int value = requireInt("recall_top_k", v.get("recall_top_k"));
            if (value <= 0) throw new SettingsError("recall_top_k must be > 0, got %d".formatted(value));
            t.recallTopK = value;
        }
        if (v.containsKey("recall_min_score")) {
            double value = requireFloat("recall_min_score", v.get("recall_min_score"));
            if (!(value >= 0.0 && value < 1.0)) {
                throw new SettingsError("MEMORY_RECALL_MIN_SCORE must be in [0, 1), got %s".formatted(value));
            }
            t.recallMinScore = value;
        }
        if (v.containsKey("dedup_prefilter")) {
            t.dedupPrefilter = requireBool("dedup_prefilter", v.get("dedup_prefilter"));
        }
        if (v.containsKey("dedup_skip_cosine")) {
            double value = requireFloat("dedup_skip_cosine", v.get("dedup_skip_cosine"));
            if (!(value >= 0.0 && value < 1.0)) {
                throw new SettingsError("MEMORY_DEDUP_SKIP_COSINE must be in [0, 1), got %s".formatted(value));
            }
            t.dedupSkipCosine = value;
        }
        if (v.containsKey("salience_exempt_threshold")) {
            double value = requireFloat("salience_exempt_threshold", v.get("salience_exempt_threshold"));
            if (!(value >= 0.0 && value < 1.0)) {
                throw new SettingsError("MEMORY_SALIENCE_EXEMPT_THRESHOLD must be in [0, 1), got %s".formatted(value));
            }
            t.salienceExemptThreshold = value;
        }
        if (v.containsKey("rerank_enabled")) {
            t.rerankEnabled = requireBool("rerank_enabled", v.get("rerank_enabled"));
        }
        if (v.containsKey("rerank_pool")) {
            int value = requireInt("rerank_pool", v.get("rerank_pool"));
            if (value <= 0) {
                throw new SettingsError("MEMORY_RERANK_POOL must be > 0, got %d".formatted(value));
            }
            t.rerankPool = value;
        }
        if (v.containsKey("weight_vector")) {
            double value = requireFloat("weight_vector", v.get("weight_vector"));
            if (!(value >= 0.0 && value <= 1.0)) throw new SettingsError("weight_vector must be in [0, 1], got %s".formatted(value));
            t.weightVector = value;
        }
        if (v.containsKey("weight_keyword")) {
            double value = requireFloat("weight_keyword", v.get("weight_keyword"));
            if (!(value >= 0.0 && value <= 1.0)) throw new SettingsError("weight_keyword must be in [0, 1], got %s".formatted(value));
            t.weightKeyword = value;
        }
        if (v.containsKey("weight_recency")) {
            double value = requireFloat("weight_recency", v.get("weight_recency"));
            if (!(value >= 0.0 && value <= 1.0)) throw new SettingsError("weight_recency must be in [0, 1], got %s".formatted(value));
            t.weightRecency = value;
        }
        if (v.containsKey("weight_salience")) {
            double value = requireFloat("weight_salience", v.get("weight_salience"));
            if (!(value >= 0.0 && value <= 1.0)) throw new SettingsError("weight_salience must be in [0, 1], got %s".formatted(value));
            t.weightSalience = value;
        }
        if (v.containsKey("access_prior_enabled")) {
            t.accessPriorEnabled = requireBool("access_prior_enabled", v.get("access_prior_enabled"));
        }
        if (v.containsKey("extraction_self_check")) {
            t.extractionSelfCheck = requireBool("extraction_self_check", v.get("extraction_self_check"));
        }
        if (v.containsKey("weight_access")) {
            double value = requireFloat("weight_access", v.get("weight_access"));
            if (!(value >= 0.0 && value <= 1.0)) throw new SettingsError("weight_access must be in [0, 1], got %s".formatted(value));
            t.weightAccess = value;
        }
        double weightSum = t.weightVector + t.weightKeyword + t.weightRecency + t.weightSalience
                + t.weightAccess;
        if (Math.abs(weightSum - 1.0) > 0.01) {
            throw new SettingsError(
                    "memory hybrid weights must sum to 1.0 (±0.01), got %s from (%s, %s, %s, %s, access=%s)"
                            .formatted(weightSum, t.weightVector, t.weightKeyword, t.weightRecency,
                                    t.weightSalience, t.weightAccess));
        }
        if (v.containsKey("context_max_chars")) {
            int value = requireInt("context_max_chars", v.get("context_max_chars"));
            if (value <= 0) throw new SettingsError("context_max_chars must be > 0, got %d".formatted(value));
            t.contextMaxChars = value;
        }
        if (v.containsKey("context_max_tokens")) {
            int value = requireInt("context_max_tokens", v.get("context_max_tokens"));
            if (value <= 0) throw new SettingsError("context_max_tokens must be > 0, got %d".formatted(value));
            t.contextMaxTokens = value;
        }
        if (v.containsKey("context_snapshot_max")) {
            int value = requireInt("context_snapshot_max", v.get("context_snapshot_max"));
            if (value <= 0) throw new SettingsError("context_snapshot_max must be > 0, got %d".formatted(value));
            t.contextSnapshotMax = value;
        }
        if (v.containsKey("capture_enabled")) t.captureEnabled = requireBool("capture_enabled", v.get("capture_enabled"));
        if (v.containsKey("capture_every_turns")) {
            int value = requireInt("capture_every_turns", v.get("capture_every_turns"));
            if (value < 1) throw new SettingsError("capture_every_turns must be >= 1, got %d".formatted(value));
            t.captureEveryTurns = value;
        }
        if (v.containsKey("pipeline_profile")) {
            String value = v.get("pipeline_profile");
            if (!KNOWN_PIPELINE_PROFILES.contains(value)) {
                throw new SettingsError("unknown MEMORY_PIPELINE_PROFILE '%s'; expected one of %s"
                        .formatted(value, sorted(KNOWN_PIPELINE_PROFILES)));
            }
            t.pipelineProfile = value;
        }
        if (v.containsKey("summary_enabled")) t.summaryEnabled = requireBool("summary_enabled", v.get("summary_enabled"));
        if (v.containsKey("summary_trigger_messages")) {
            int value = requireInt("summary_trigger_messages", v.get("summary_trigger_messages"));
            if (value < 1) throw new SettingsError("summary_trigger_messages must be >= 1, got %d".formatted(value));
            t.summaryTriggerMessages = value;
        }
        if (v.containsKey("summary_min_new_messages")) {
            int value = requireInt("summary_min_new_messages", v.get("summary_min_new_messages"));
            if (value < 1) throw new SettingsError("summary_min_new_messages must be >= 1, got %d".formatted(value));
            t.summaryMinNewMessages = value;
        }
        if (v.containsKey("profile_enabled")) t.profileEnabled = requireBool("profile_enabled", v.get("profile_enabled"));
        if (v.containsKey("profile_max_chars")) {
            int value = requireInt("profile_max_chars", v.get("profile_max_chars"));
            if (value <= 0) throw new SettingsError("profile_max_chars must be > 0, got %d".formatted(value));
            t.profileMaxChars = value;
        }
        if (v.containsKey("episodic_ttl_days")) {
            int value = requireInt("episodic_ttl_days", v.get("episodic_ttl_days"));
            // 0 是合法值：表示 episodic 记忆不过期。
            if (value < 0) throw new SettingsError("memory_episodic_ttl_days must be >= 0, got %d".formatted(value));
            t.episodicTtlDays = value;
        }
        if (v.containsKey("time_decay_half_life_days")) {
            double value = requireFloat("time_decay_half_life_days", v.get("time_decay_half_life_days"));
            if (!(value > 0)) throw new SettingsError("time_decay_half_life_days must be > 0, got %s".formatted(value));
            t.timeDecayHalfLifeDays = value;
        }
        if (v.containsKey("vector_pushdown")) {
            t.vectorPushdown = requireBool("vector_pushdown", v.get("vector_pushdown"));
        }
        if (v.containsKey("bm25_pushdown")) {
            t.bm25Pushdown = requireBool("bm25_pushdown", v.get("bm25_pushdown"));
        }
        if (v.containsKey("extraction_max_input_chars")) {
            int value = requireInt("extraction_max_input_chars", v.get("extraction_max_input_chars"));
            if (value <= 0) throw new SettingsError("extraction_max_input_chars must be > 0, got %d".formatted(value));
            t.extractionMaxInputChars = value;
        }
        if (v.containsKey("extraction_max_messages")) {
            int value = requireInt("extraction_max_messages", v.get("extraction_max_messages"));
            if (value <= 0) throw new SettingsError("extraction_max_messages must be > 0, got %d".formatted(value));
            t.extractionMaxMessages = value;
        }
        if (v.containsKey("doc_chunk_chars")) {
            int value = requireInt("doc_chunk_chars", v.get("doc_chunk_chars"));
            if (value <= 0) throw new SettingsError("doc_chunk_chars must be > 0, got %d".formatted(value));
            t.docChunkChars = value;
        }
        if (v.containsKey("doc_chunk_overlap")) {
            int value = requireInt("doc_chunk_overlap", v.get("doc_chunk_overlap"));
            if (value < 0) throw new SettingsError("doc_chunk_overlap must be >= 0, got %d".formatted(value));
            // 重叠必须小于块长，否则分块会陷入死循环。
            if (value >= t.docChunkChars) {
                throw new SettingsError("doc_chunk_overlap must be < doc_chunk_chars (%d), got %d"
                        .formatted(t.docChunkChars, value));
            }
            t.docChunkOverlap = value;
        }
        if (v.containsKey("mysql_pool_size")) {
            int value = requireInt("mysql_pool_size", v.get("mysql_pool_size"));
            if (value <= 0) throw new SettingsError("mysql_pool_size must be > 0, got %d".formatted(value));
            t.mysqlPoolSize = value;
        }
        if (v.containsKey("auth_secret")) t.authSecret = Secret.of(v.get("auth_secret"));
        if (v.containsKey("auth_replay_window_seconds")) {
            int value = requireInt("auth_replay_window_seconds", v.get("auth_replay_window_seconds"));
            if (value < 0) {
                throw new SettingsError("memory_auth_replay_window_seconds must be >= 0, got %d".formatted(value));
            }
            t.authReplayWindowSeconds = value;
        }
        if (v.containsKey("auth_replay_cache_limit")) {
            int value = requireInt("auth_replay_cache_limit", v.get("auth_replay_cache_limit"));
            if (value < 1) {
                throw new SettingsError("memory_auth_replay_cache_limit must be >= 1, got %d".formatted(value));
            }
            t.authReplayCacheLimit = value;
        }
        if (v.containsKey("sensitive_content_filter")) {
            t.sensitiveContentFilter = requireBool("sensitive_content_filter", v.get("sensitive_content_filter"));
        }
        if (v.containsKey("compaction_enabled")) {
            t.compactionEnabled = requireBool("compaction_enabled", v.get("compaction_enabled"));
        }
        if (v.containsKey("compaction_ratio")) {
            double value = requireFloat("compaction_ratio", v.get("compaction_ratio"));
            if (!(value > 0.0 && value < 1.0)) {
                throw new SettingsError("MEMORY_COMPACTION_RATIO must be in (0, 1), got %s".formatted(value));
            }
            t.compactionRatio = value;
        }
        if (v.containsKey("compaction_keep_recent_turns")) {
            int value = requireInt("compaction_keep_recent_turns", v.get("compaction_keep_recent_turns"));
            if (value < 1) {
                throw new SettingsError("MEMORY_COMPACTION_KEEP_RECENT_TURNS must be >= 1, got %d".formatted(value));
            }
            t.compactionKeepRecentTurns = value;
        }
        // 四域预算拆分（条目 15）：四键均 >= 0（0 = 关/沿用既有口径，负数拒绝）。
        if (v.containsKey("context_budget_system_tokens")) {
            int value = requireInt("context_budget_system_tokens", v.get("context_budget_system_tokens"));
            if (value < 0) throw new SettingsError("context_budget_system_tokens must be >= 0, got %d".formatted(value));
            t.contextBudgetSystemTokens = value;
        }
        if (v.containsKey("context_budget_history_tokens")) {
            int value = requireInt("context_budget_history_tokens", v.get("context_budget_history_tokens"));
            if (value < 0) throw new SettingsError("context_budget_history_tokens must be >= 0, got %d".formatted(value));
            t.contextBudgetHistoryTokens = value;
        }
        if (v.containsKey("context_budget_tool_result_tokens")) {
            int value = requireInt("context_budget_tool_result_tokens", v.get("context_budget_tool_result_tokens"));
            if (value < 0) throw new SettingsError("context_budget_tool_result_tokens must be >= 0, got %d".formatted(value));
            t.contextBudgetToolResultTokens = value;
        }
        if (v.containsKey("context_budget_injection_tokens")) {
            int value = requireInt("context_budget_injection_tokens", v.get("context_budget_injection_tokens"));
            if (value < 0) throw new SettingsError("context_budget_injection_tokens must be >= 0, got %d".formatted(value));
            t.contextBudgetInjectionTokens = value;
        }
        if (v.containsKey("extract_max_attempts")) {
            int value = requireInt("extract_max_attempts", v.get("extract_max_attempts"));
            if (value < 1) throw new SettingsError("MEMORY_EXTRACT_MAX_ATTEMPTS must be >= 1, got %d".formatted(value));
            t.extractMaxAttempts = value;
        }
        if (v.containsKey("extract_timeout_seconds")) {
            double value = requireFloat("extract_timeout_seconds", v.get("extract_timeout_seconds"));
            if (!(value > 0)) throw new SettingsError("MEMORY_EXTRACT_TIMEOUT_SECONDS must be > 0, got %s".formatted(value));
            t.extractTimeoutSeconds = value;
        }
        if (v.containsKey("extract_fallback")) {
            String value = v.get("extract_fallback").strip().toLowerCase(Locale.ROOT);
            if (!value.equals("heuristic") && !value.equals("none")) {
                throw new SettingsError("MEMORY_EXTRACT_FALLBACK must be heuristic|none, got '%s'".formatted(value));
            }
            t.extractFallback = value;
        }
    }

    private static void applyPlanner(Settings s, Map<String, String> v) {
        PlannerSettings t = s.planner;
        if (v.containsKey("approval")) {
            t.planApproval = requireBool("approval", v.get("approval"));
        }
        if (v.containsKey("max_subtasks")) {
            int value = requireInt("max_subtasks", v.get("max_subtasks"));
            if (value < 1) throw new SettingsError("max_subtasks must be >= 1, got %d".formatted(value));
            t.maxSubtasks = value;
        }
        if (v.containsKey("subtask_tool_rounds")) {
            int value = requireInt("subtask_tool_rounds", v.get("subtask_tool_rounds"));
            if (value < 1) throw new SettingsError("subtask_tool_rounds must be >= 1, got %d".formatted(value));
            t.subtaskToolRounds = value;
        }
        if (v.containsKey("max_replans")) {
            int value = requireInt("max_replans", v.get("max_replans"));
            if (value < 1) throw new SettingsError("max_replans must be >= 1, got %d".formatted(value));
            t.maxReplans = value;
        }
        if (v.containsKey("min_summary_chars")) {
            int value = requireInt("min_summary_chars", v.get("min_summary_chars"));
            if (value < 0) throw new SettingsError("PLANNER_MIN_SUMMARY_CHARS must be >= 0, got %d".formatted(value));
            t.minSummaryChars = value;
        }
        if (v.containsKey("verdict")) {
            String value = v.get("verdict").strip().toLowerCase(java.util.Locale.ROOT);
            if (!value.isEmpty() && !"off".equals(value) && !"llm".equals(value)) {
                throw new SettingsError(
                        "PLANNER_VERDICT must be one of '', 'off', 'llm', got '%s'".formatted(value));
            }
            t.verdict = "llm".equals(value) ? "llm" : "";
        }
        if (v.containsKey("replan_on_verdict_fail")) {
            t.replanOnVerdictFail = requireBool("replan_on_verdict_fail", v.get("replan_on_verdict_fail"));
        }
    }

    private static void applyMiner(Settings s, Map<String, String> v) {
        MinerSettings t = s.miner;
        if (v.containsKey("max_candidates")) {
            int value = requireInt("max_candidates", v.get("max_candidates"));
            if (value < 1) throw new SettingsError("max_candidates must be >= 1, got %d".formatted(value));
            t.maxCandidates = value;
        }
        if (v.containsKey("seed_query_count")) {
            int value = requireInt("seed_query_count", v.get("seed_query_count"));
            if (value < 1) throw new SettingsError("seed_query_count must be >= 1, got %d".formatted(value));
            t.seedQueryCount = value;
        }
        if (v.containsKey("extract_concurrency")) {
            int value = requireInt("extract_concurrency", v.get("extract_concurrency"));
            if (value < 1) throw new SettingsError("extract_concurrency must be >= 1, got %d".formatted(value));
            t.extractConcurrency = value;
        }
        if (v.containsKey("fetch_max_chars")) {
            int value = requireInt("fetch_max_chars", v.get("fetch_max_chars"));
            if (value < 1000) throw new SettingsError("MINER_FETCH_MAX_CHARS must be >= 1000, got %d".formatted(value));
            t.fetchMaxChars = value;
        }
        if (v.containsKey("fetch_tool_name")) t.fetchToolName = requireStr("fetch_tool_name", v.get("fetch_tool_name"));
        if (v.containsKey("artifact_dir")) t.artifactDir = requireStr("artifact_dir", v.get("artifact_dir"));
        if (v.containsKey("thin_extract_retry")) {
            t.thinExtractRetry = requireBool("thin_extract_retry", v.get("thin_extract_retry"));
        }
    }

    private static void applyTaskRouting(Settings s, Map<String, String> v) {
        TaskRoutingSettings t = s.taskRouting;
        if (v.containsKey("enabled")) t.enabled = requireBool("enabled", v.get("enabled"));
        if (v.containsKey("patterns")) {
            String value = requireStr("patterns", v.get("patterns"));
            try {
                java.util.regex.Pattern.compile(value);
            } catch (java.util.regex.PatternSyntaxException e) {
                throw new SettingsError("TASK_ROUTING_PATTERNS is not a valid regex: " + e.getMessage());
            }
            t.patterns = value;
        }
    }

    private static void applyScheduler(Settings s, Map<String, String> v) {
        SchedulerSettings t = s.scheduler;
        if (v.containsKey("enabled")) t.enabled = requireBool("enabled", v.get("enabled"));
        if (v.containsKey("jobs_json")) t.jobsJson = requireStr("jobs_json", v.get("jobs_json"));
    }

    private static void applyRetention(Settings s, Map<String, String> v) {
        RetentionSettings t = s.retention;
        if (v.containsKey("enabled")) t.enabled = requireBool("enabled", v.get("enabled"));
        if (v.containsKey("dry_run")) t.dryRun = requireBool("dry_run", v.get("dry_run"));
        if (v.containsKey("max_idle_days")) {
            int value = requireInt("max_idle_days", v.get("max_idle_days"));
            if (value < 1) throw new SettingsError("RETENTION_MAX_IDLE_DAYS must be >= 1, got %d".formatted(value));
            t.maxIdleDays = value;
        }
        if (v.containsKey("batch_size")) {
            int value = requireInt("batch_size", v.get("batch_size"));
            if (value < 1) throw new SettingsError("RETENTION_BATCH_SIZE must be >= 1, got %d".formatted(value));
            t.batchSize = value;
        }
        if (v.containsKey("audit_enabled")) t.auditEnabled = requireBool("audit_enabled", v.get("audit_enabled"));
        if (v.containsKey("audit_days")) {
            int value = requireInt("audit_days", v.get("audit_days"));
            if (value < 1) throw new SettingsError("RETENTION_AUDIT_DAYS must be >= 1, got %d".formatted(value));
            t.auditDays = value;
        }
    }

    private static void applyRun(Settings s, Map<String, String> v) {
        RunSettings t = s.run;
        if (v.containsKey("max_attempts")) {
            int value = requireInt("max_attempts", v.get("max_attempts"));
            if (value < 1) throw new SettingsError("RUN_MAX_ATTEMPTS must be >= 1, got %d".formatted(value));
            t.maxAttempts = value;
        }
        if (v.containsKey("lease_seconds")) {
            int value = requireInt("lease_seconds", v.get("lease_seconds"));
            if (value < 1) throw new SettingsError("RUN_LEASE_SECONDS must be >= 1, got %d".formatted(value));
            t.leaseSeconds = value;
        }
        if (v.containsKey("heartbeat_seconds")) {
            int value = requireInt("heartbeat_seconds", v.get("heartbeat_seconds"));
            if (value < 1) throw new SettingsError("RUN_HEARTBEAT_SECONDS must be >= 1, got %d".formatted(value));
            t.heartbeatSeconds = value;
        }
        if (v.containsKey("busy_max_retries")) {
            int value = requireInt("busy_max_retries", v.get("busy_max_retries"));
            if (value < 0) throw new SettingsError("RUN_BUSY_MAX_RETRIES must be >= 0, got %d".formatted(value));
            t.busyMaxRetries = value;
        }
        if (v.containsKey("busy_retry_seconds")) {
            int value = requireInt("busy_retry_seconds", v.get("busy_retry_seconds"));
            if (value < 0) throw new SettingsError("RUN_BUSY_RETRY_SECONDS must be >= 0, got %d".formatted(value));
            t.busyRetrySeconds = value;
        }
        if (v.containsKey("max_active_per_user")) {
            int value = requireInt("max_active_per_user", v.get("max_active_per_user"));
            if (value < 0) throw new SettingsError("RUN_MAX_ACTIVE_PER_USER must be >= 0 (0 = unlimited), got %d".formatted(value));
            t.maxActivePerUser = value;
        }
        if (v.containsKey("execution_mode")) {
            String mode = v.get("execution_mode").trim().toLowerCase(java.util.Locale.ROOT);
            if (!mode.equals("inline") && !mode.equals("queue")) {
                throw new SettingsError("RUN_EXECUTION_MODE must be inline or queue, got '%s'".formatted(v.get("execution_mode")));
            }
            t.executionMode = mode;
        }
        if (v.containsKey("auto_takeover")) t.autoTakeover = requireBool("auto_takeover", v.get("auto_takeover"));
        if (v.containsKey("queue_url")) t.queueUrl = Secret.of(v.get("queue_url").trim());
        String queueUrl = t.queueUrl.value();
        if (!queueUrl.isEmpty()) {
            String lower = queueUrl.toLowerCase(java.util.Locale.ROOT);
            if (!lower.startsWith("amqp://") && !lower.startsWith("amqps://")) {
                throw new SettingsError("RUN_QUEUE_URL must start with amqp:// or amqps://, got '%s'"
                        .formatted(queueUrl));
            }
        }
        if ("queue".equals(t.executionMode) && queueUrl.isEmpty()) {
            throw new SettingsError("RUN_QUEUE_URL must be set when RUN_EXECUTION_MODE=queue");
        }
        if (v.containsKey("queue_name")) {
            String name = v.get("queue_name").trim();
            if (!name.matches("[A-Za-z0-9_.-]{1,128}")) {
                throw new SettingsError("RUN_QUEUE_NAME invalid: '%s'".formatted(name));
            }
            t.queueName = name;
        }
        if (v.containsKey("reaper_interval_seconds")) {
            int value = requireInt("reaper_interval_seconds", v.get("reaper_interval_seconds"));
            if (value < 1) throw new SettingsError("RUN_REAPER_INTERVAL_SECONDS must be >= 1, got %d".formatted(value));
            t.reaperIntervalSeconds = value;
        }
        if (v.containsKey("worker_concurrency")) {
            int value = requireInt("worker_concurrency", v.get("worker_concurrency"));
            if (value < 1) throw new SettingsError("RUN_WORKER_CONCURRENCY must be >= 1, got %d".formatted(value));
            t.workerConcurrency = value;
        }
        if (v.containsKey("worker_maintenance_enabled")) t.workerMaintenanceEnabled = requireBool("worker_maintenance_enabled", v.get("worker_maintenance_enabled"));
        if (v.containsKey("worker_relay_enabled")) t.workerRelayEnabled = requireBool("worker_relay_enabled", v.get("worker_relay_enabled"));
        if (v.containsKey("outbox_relay_enabled")) t.outboxRelayEnabled = requireBool("outbox_relay_enabled", v.get("outbox_relay_enabled"));
        if (v.containsKey("drain_timeout_seconds")) {
            int value = requireInt("drain_timeout_seconds", v.get("drain_timeout_seconds"));
            if (value < 1) throw new SettingsError("RUN_DRAIN_TIMEOUT_SECONDS must be >= 1, got %d".formatted(value));
            t.drainTimeoutSeconds = value;
        }
        if (v.containsKey("queue_stale_seconds")) {
            int value = requireInt("queue_stale_seconds", v.get("queue_stale_seconds"));
            if (value < 1) throw new SettingsError("RUN_QUEUE_STALE_SECONDS must be >= 1, got %d".formatted(value));
            t.queueStaleSeconds = value;
        }
        if (v.containsKey("reaper_batch")) {
            int value = requireInt("reaper_batch", v.get("reaper_batch"));
            if (value < 1) throw new SettingsError("RUN_REAPER_BATCH must be >= 1, got %d".formatted(value));
            t.reaperBatch = value;
        }
        if (v.containsKey("retention_days")) {
            int value = requireInt("retention_days", v.get("retention_days"));
            if (value < 1) throw new SettingsError("RUN_RETENTION_DAYS must be >= 1, got %d".formatted(value));
            t.retentionDays = value;
        }
        if (v.containsKey("events_retention_days")) {
            int value = requireInt("events_retention_days", v.get("events_retention_days"));
            if (value < 1) throw new SettingsError("RUN_EVENTS_RETENTION_DAYS must be >= 1, got %d".formatted(value));
            t.eventsRetentionDays = value;
        }
        if (v.containsKey("interrupted_ttl_seconds")) {
            int value = requireInt("interrupted_ttl_seconds", v.get("interrupted_ttl_seconds"));
            if (value < 1) throw new SettingsError("RUN_INTERRUPTED_TTL_SECONDS must be >= 1, got %d".formatted(value));
            t.interruptedTtlSeconds = value;
        }
        if (v.containsKey("live_stream")) {
            String mode = v.get("live_stream").trim().toLowerCase(java.util.Locale.ROOT);
            if (!mode.equals("redis-stream") && !mode.equals("off")) {
                throw new SettingsError("RUN_LIVE_STREAM must be redis-stream or off, got '%s'".formatted(v.get("live_stream")));
            }
            t.liveStream = mode;
        }
        if (v.containsKey("sse_idle_probe_ms")) {
            int value = requireInt("sse_idle_probe_ms", v.get("sse_idle_probe_ms"));
            if (value < 50) throw new SettingsError("RUN_SSE_IDLE_PROBE_MS must be >= 50, got %d".formatted(value));
            t.sseIdleProbeMs = value;
        }
        if (v.containsKey("sse_max_per_user")) {
            int value = requireInt("sse_max_per_user", v.get("sse_max_per_user"));
            if (value < 1) throw new SettingsError("RUN_SSE_MAX_PER_USER must be >= 1, got %d".formatted(value));
            t.sseMaxPerUser = value;
        }
        if (v.containsKey("sse_replay_batch")) {
            int value = requireInt("sse_replay_batch", v.get("sse_replay_batch"));
            if (value < 1) throw new SettingsError("RUN_SSE_REPLAY_BATCH must be >= 1, got %d".formatted(value));
            t.sseReplayBatch = value;
        }
        if (v.containsKey("events_prune_keep")) {
            int value = requireInt("events_prune_keep", v.get("events_prune_keep"));
            if (value < 1) throw new SettingsError("RUN_EVENTS_PRUNE_KEEP must be >= 1, got %d".formatted(value));
            t.eventsPruneKeep = value;
        }
    }

    private static void applyUsage(Settings s, Map<String, String> v) {
        UsageSettings t = s.usage;
        if (v.containsKey("enabled")) {
            t.enabled = requireBool("USAGE_ENABLED", v.get("enabled"));
        }
        if (v.containsKey("flush_interval_ms")) {
            int value = requireInt("USAGE_FLUSH_INTERVAL_MS", v.get("flush_interval_ms"));
            if (value < 10) {
                throw new SettingsError("USAGE_FLUSH_INTERVAL_MS must be >= 10, got " + value);
            }
            t.flushIntervalMs = value;
        }
        if (v.containsKey("batch_size")) {
            int value = requireInt("USAGE_BATCH_SIZE", v.get("batch_size"));
            if (value < 1) {
                throw new SettingsError("USAGE_BATCH_SIZE must be >= 1, got " + value);
            }
            t.batchSize = value;
        }
        if (v.containsKey("queue_capacity")) {
            int value = requireInt("USAGE_QUEUE_CAPACITY", v.get("queue_capacity"));
            if (value < 1) {
                throw new SettingsError("USAGE_QUEUE_CAPACITY must be >= 1, got " + value);
            }
            t.queueCapacity = value;
        }
        if (v.containsKey("window_seconds")) {
            int value = requireInt("USAGE_WINDOW_SECONDS", v.get("window_seconds"));
            if (value < 1) {
                throw new SettingsError("USAGE_WINDOW_SECONDS must be >= 1, got " + value);
            }
            t.windowSeconds = value;
        }
    }

    private static void applyObservability(Settings s, Map<String, String> v) {
        ObservabilitySettings t = s.observability;
        if (v.containsKey("log_json")) t.logJson = requireBool("log_json", v.get("log_json"));
        if (v.containsKey("health_probe_model")) t.healthProbeModel = requireBool("health_probe_model", v.get("health_probe_model"));
        if (v.containsKey("health_probe_model_timeout_ms")) {
            int value = requireInt("HEALTH_PROBE_MODEL_TIMEOUT_MS", v.get("health_probe_model_timeout_ms"));
            if (value < 100 || value > 60000) {
                throw new SettingsError("HEALTH_PROBE_MODEL_TIMEOUT_MS must be between 100 and 60000, got " + value);
            }
            t.healthProbeModelTimeoutMs = value;
        }
        if (v.containsKey("health_probe_model_retries")) {
            int value = requireInt("HEALTH_PROBE_MODEL_RETRIES", v.get("health_probe_model_retries"));
            if (value < 0 || value > 5) {
                throw new SettingsError("HEALTH_PROBE_MODEL_RETRIES must be between 0 and 5, got " + value);
            }
            t.healthProbeModelRetries = value;
        }
        if (v.containsKey("health_probe_model_soft")) {
            t.healthProbeModelSoft = requireBool("health_probe_model_soft", v.get("health_probe_model_soft"));
        }
        if (v.containsKey("metrics_token")) t.metricsToken = Secret.of(v.get("metrics_token"));
        if (v.containsKey("slow_request_threshold_seconds")) {
            t.slowRequestThresholdSeconds = requirePositiveSeconds("SLOW_REQUEST_THRESHOLD_SECONDS",
                    v.get("slow_request_threshold_seconds"));
        }
        if (v.containsKey("langsmith_tracing")) {
            t.langsmithTracing = requireBool("langsmith_tracing", v.get("langsmith_tracing"));
        }
        if (v.containsKey("langsmith_api_key")) {
            t.langsmithApiKey = Secret.of(v.get("langsmith_api_key"));
        }
    }

    private static void applyLogQueue(Settings s, Map<String, String> v) {
        LogQueueSettings t = s.logQueue;
        if (v.containsKey("enabled")) t.enabled = requireBool("enabled", v.get("enabled"));
        if (v.containsKey("backend")) {
            String value = requireStr("backend", v.get("backend"));
            if (!KNOWN_LOG_QUEUE_BACKENDS.contains(value)) {
                throw new SettingsError("unknown LOG_QUEUE_BACKEND '%s'; expected one of %s"
                        .formatted(value, sorted(KNOWN_LOG_QUEUE_BACKENDS)));
            }
            t.backend = value;
        }
        if (v.containsKey("url")) {
            String raw = requireStr("url", v.get("url"));
            String scheme = raw.contains("://")
                    ? raw.substring(0, raw.indexOf("://")).toLowerCase(Locale.ROOT) : "";
            if (!KNOWN_LOG_QUEUE_URL_SCHEMES.contains(scheme)) {
                // 只报 scheme、不回显 URL：URL 可能内嵌密码（护栏）。
                throw new SettingsError(
                        "LOG_QUEUE_URL must start with one of %s://, got scheme '%s'"
                                .formatted(sorted(KNOWN_LOG_QUEUE_URL_SCHEMES), scheme));
            }
            t.url = Secret.of(raw);
        }
        if (v.containsKey("password")) t.password = Secret.of(v.get("password"));
        if (v.containsKey("exchange")) t.exchange = validateLogQueueName("LOG_QUEUE_EXCHANGE", v.get("exchange"));
        if (v.containsKey("queue")) t.queue = validateLogQueueName("LOG_QUEUE_QUEUE", v.get("queue"));
        if (v.containsKey("vhost")) {
            String value = requireStr("vhost", v.get("vhost"));
            if (!value.isEmpty() && !LOG_QUEUE_VHOST_RE.matcher(value).matches()) {
                throw new SettingsError("LOG_QUEUE_VHOST must match '%s', got '%s'"
                        .formatted(LOG_QUEUE_VHOST_RE.pattern(), value));
            }
            t.vhost = value;
        }
        if (v.containsKey("queue_size")) {
            int value = requireInt("queue_size", v.get("queue_size"));
            if (value < 1) throw new SettingsError("LOG_QUEUE_QUEUE_SIZE must be >= 1, got %d".formatted(value));
            t.queueSize = value;
        }
        if (v.containsKey("batch_size")) {
            int value = requireInt("batch_size", v.get("batch_size"));
            if (value < 1) throw new SettingsError("LOG_QUEUE_BATCH_SIZE must be >= 1, got %d".formatted(value));
            t.batchSize = value;
        }
        if (v.containsKey("flush_interval_seconds")) {
            t.flushIntervalSeconds = requirePositiveSeconds("LOG_QUEUE_FLUSH_INTERVAL_SECONDS",
                    v.get("flush_interval_seconds"));
        }
        if (v.containsKey("reconnect_max_seconds")) {
            t.reconnectMaxSeconds = requirePositiveSeconds("LOG_QUEUE_RECONNECT_MAX_SECONDS",
                    v.get("reconnect_max_seconds"));
        }
        if (v.containsKey("drain_timeout_seconds")) {
            t.drainTimeoutSeconds = requirePositiveSeconds("LOG_QUEUE_DRAIN_TIMEOUT_SECONDS",
                    v.get("drain_timeout_seconds"));
        }
        if (v.containsKey("retention_days")) {
            int value = requireInt("retention_days", v.get("retention_days"));
            if (value < 0) throw new SettingsError("LOG_QUEUE_RETENTION_DAYS must be >= 0, got %d".formatted(value));
            t.retentionDays = value;
        }
    }

    private static double requirePositiveSeconds(String envName, String value) {
        double parsed;
        try {
            parsed = Double.parseDouble(value == null ? "" : value.trim());
        } catch (NumberFormatException e) {
            throw new SettingsError("%s must be a number, got '%s'".formatted(envName, value));
        }
        if (!(parsed > 0) || !Double.isFinite(parsed)) {
            throw new SettingsError("%s must be finite and > 0".formatted(envName));
        }
        return parsed;
    }

    private static String validateLogQueueName(String envName, String value) {
        String raw = requireStr(envName.toLowerCase(Locale.ROOT), value);
        if (!LOG_QUEUE_NAME_RE.matcher(raw).matches()) {
            throw new SettingsError("%s must match '%s', got '%s'"
                    .formatted(envName, LOG_QUEUE_NAME_RE.pattern(), raw));
        }
        if (raw.startsWith(LOG_QUEUE_RESERVED_PREFIX)) {
            throw new SettingsError("%s must not start with '%s' (reserved for RabbitMQ pre-declared entities)"
                    .formatted(envName, LOG_QUEUE_RESERVED_PREFIX));
        }
        return raw;
    }

    private static void applyRateLimit(Settings s, Map<String, String> v) {
        RateLimitSettings t = s.rateLimit;
        if (v.containsKey("enabled")) t.enabled = requireBool("enabled", v.get("enabled"));
        if (v.containsKey("requests_per_minute")) {
            int value = requireInt("requests_per_minute", v.get("requests_per_minute"));
            if (value < 1) {
                throw new SettingsError("RATE_LIMIT_REQUESTS_PER_MINUTE must be >= 1, got %d".formatted(value));
            }
            t.requestsPerMinute = value;
        }
        if (v.containsKey("burst")) {
            int value = requireInt("burst", v.get("burst"));
            if (value < 1) {
                throw new SettingsError("RATE_LIMIT_BURST must be >= 1, got %d".formatted(value));
            }
            t.burst = value;
        }
        if (v.containsKey("fail_open")) t.failOpen = requireBool("fail_open", v.get("fail_open"));
        if (v.containsKey("protected_prefixes")) {
            List<String> prefixes = parseCsvOrJsonList(v.get("protected_prefixes"), "RATE_LIMIT_PROTECTED_PREFIXES");
            for (String prefix : prefixes) {
                if (!prefix.startsWith("/")) {
                    throw new SettingsError("RATE_LIMIT_PROTECTED_PREFIXES entries must start with '/': [%s]"
                            .formatted(prefix));
                }
            }
            t.protectedPrefixes = prefixes;
        }
    }

    private static void applyIdempotency(Settings s, Map<String, String> v) {
        IdempotencySettings t = s.idempotency;
        if (v.containsKey("enabled")) t.enabled = requireBool("enabled", v.get("enabled"));
        if (v.containsKey("ttl_seconds")) {
            int value = requireInt("ttl_seconds", v.get("ttl_seconds"));
            if (value < 1) {
                throw new SettingsError("IDEMPOTENCY_TTL_SECONDS must be >= 1, got %d".formatted(value));
            }
            t.ttlSeconds = value;
        }
        if (v.containsKey("protected_prefixes")) {
            List<String> prefixes = parseCsvOrJsonList(v.get("protected_prefixes"), "IDEMPOTENCY_PROTECTED_PREFIXES");
            for (String prefix : prefixes) {
                if (!prefix.startsWith("/")) {
                    throw new SettingsError("IDEMPOTENCY_PROTECTED_PREFIXES entries must start with '/': [%s]"
                            .formatted(prefix));
                }
            }
            t.protectedPrefixes = prefixes;
        }
    }

    private static void applyTaskQueue(Settings s, Map<String, String> v) {
        TaskQueueSettings t = s.taskQueue;
        if (v.containsKey("enabled")) t.enabled = requireBool("enabled", v.get("enabled"));
        if (v.containsKey("backend")) {
            String value = requireStr("backend", v.get("backend"));
            if (!KNOWN_TASK_QUEUE_BACKENDS.contains(value)) {
                throw new SettingsError("unknown TASK_QUEUE_BACKEND '%s'; expected one of %s"
                        .formatted(value, sorted(KNOWN_TASK_QUEUE_BACKENDS)));
            }
            t.backend = value;
        }
        if (v.containsKey("url")) {
            String raw = requireStr("url", v.get("url"));
            String scheme = raw.contains("://")
                    ? raw.substring(0, raw.indexOf("://")).toLowerCase(Locale.ROOT) : "";
            if (!KNOWN_LOG_QUEUE_URL_SCHEMES.contains(scheme)) {
                throw new SettingsError(
                        "TASK_QUEUE_URL must start with one of %s://, got scheme '%s'"
                                .formatted(sorted(KNOWN_LOG_QUEUE_URL_SCHEMES), scheme));
            }
            t.url = Secret.of(raw);
        }
        if (v.containsKey("password")) t.password = Secret.of(v.get("password"));
        if (v.containsKey("vhost")) {
            String value = requireStr("vhost", v.get("vhost"));
            if (!value.isEmpty() && !LOG_QUEUE_VHOST_RE.matcher(value).matches()) {
                throw new SettingsError("TASK_QUEUE_VHOST must match '%s', got '%s'"
                        .formatted(LOG_QUEUE_VHOST_RE.pattern(), value));
            }
            t.vhost = value;
        }
        if (v.containsKey("exchange")) t.exchange = validateLogQueueName("TASK_QUEUE_EXCHANGE", v.get("exchange"));
        if (v.containsKey("events_exchange")) {
            t.eventsExchange = validateLogQueueName("TASK_QUEUE_EVENTS_EXCHANGE", v.get("events_exchange"));
        }
        if (v.containsKey("dead_letter_exchange")) {
            t.deadLetterExchange = validateLogQueueName("TASK_QUEUE_DEAD_LETTER_EXCHANGE",
                    v.get("dead_letter_exchange"));
        }
        if (v.containsKey("capture_queue")) {
            t.captureQueue = validateLogQueueName("TASK_QUEUE_CAPTURE_QUEUE", v.get("capture_queue"));
        }
        if (v.containsKey("ingest_queue")) {
            t.ingestQueue = validateLogQueueName("TASK_QUEUE_INGEST_QUEUE", v.get("ingest_queue"));
        }
        if (v.containsKey("scheduler_queue")) {
            t.schedulerQueue = validateLogQueueName("TASK_QUEUE_SCHEDULER_QUEUE", v.get("scheduler_queue"));
        }
        if (v.containsKey("retention_queue")) {
            t.retentionQueue = validateLogQueueName("TASK_QUEUE_RETENTION_QUEUE", v.get("retention_queue"));
        }
        if (v.containsKey("task_types")) {
            List<String> types = parseCsvOrJsonList(v.get("task_types"), "TASK_QUEUE_TASK_TYPES");
            java.util.Set<String> unknown = new java.util.TreeSet<>();
            java.util.Set<String> seen = new java.util.HashSet<>();
            java.util.Set<String> duplicates = new java.util.TreeSet<>();
            for (String type : types) {
                if (!KNOWN_TASK_TYPES.contains(type)) {
                    unknown.add(type);
                }
                if (!seen.add(type)) {
                    duplicates.add(type);
                }
            }
            if (!unknown.isEmpty()) {
                throw new SettingsError("unknown TASK_QUEUE_TASK_TYPES entries %s; expected subset of %s"
                        .formatted(unknown, sorted(KNOWN_TASK_TYPES)));
            }
            if (!duplicates.isEmpty()) {
                throw new SettingsError("TASK_QUEUE_TASK_TYPES contains duplicates: " + duplicates);
            }
            t.taskTypes = types;
        }
        if (v.containsKey("retry_delays_seconds")) {
            List<Integer> delays = parseIntList(v.get("retry_delays_seconds"), "TASK_QUEUE_RETRY_DELAYS_SECONDS");
            if (delays.isEmpty()) {
                throw new SettingsError("TASK_QUEUE_RETRY_DELAYS_SECONDS must not be empty");
            }
            for (int delay : delays) {
                if (delay < 1) {
                    throw new SettingsError("TASK_QUEUE_RETRY_DELAYS_SECONDS entries must be >= 1, got %s"
                            .formatted(delays));
                }
            }
            t.retryDelaysSeconds = delays;
        }
        if (v.containsKey("max_attempts")) {
            int value = requireInt("max_attempts", v.get("max_attempts"));
            if (value < 1) throw new SettingsError("TASK_QUEUE_MAX_ATTEMPTS must be >= 1, got %d".formatted(value));
            t.maxAttempts = value;
        }
        if (v.containsKey("prefetch_count")) {
            int value = requireInt("prefetch_count", v.get("prefetch_count"));
            if (value < 1) throw new SettingsError("TASK_QUEUE_PREFETCH_COUNT must be >= 1, got %d".formatted(value));
            t.prefetchCount = value;
        }
        if (v.containsKey("task_timeout_seconds")) {
            t.taskTimeoutSeconds = requirePositiveSeconds("TASK_QUEUE_TASK_TIMEOUT_SECONDS",
                    v.get("task_timeout_seconds"));
        }
        if (v.containsKey("reconnect_max_seconds")) {
            t.reconnectMaxSeconds = requirePositiveSeconds("TASK_QUEUE_RECONNECT_MAX_SECONDS",
                    v.get("reconnect_max_seconds"));
        }
        if (v.containsKey("embedded_worker")) {
            t.embeddedWorker = requireBool("embedded_worker", v.get("embedded_worker"));
        }
    }

    private static void applyMysqlPool(Settings s, Map<String, String> v) {
        MysqlPoolSettings t = s.mysqlPool;
        for (String key : List.of("size", "min_size", "core_size", "toollog_size", "memory_size", "filestore_size")) {
            if (!v.containsKey(key)) {
                continue;
            }
            int value = requireInt(key, v.get(key));
            if (value < 0) {
                throw new SettingsError("MYSQL_POOL_%s must be >= 0, got %d"
                        .formatted(key.toUpperCase(Locale.ROOT), value));
            }
            switch (key) {
                case "size" -> t.size = value;
                case "min_size" -> t.minSize = value;
                case "core_size" -> t.coreSize = value;
                case "toollog_size" -> t.toollogSize = value;
                case "memory_size" -> t.memorySize = value;
                case "filestore_size" -> t.filestoreSize = value;
                default -> { }
            }
        }
        if (v.containsKey("acquire_timeout_seconds")) {
            t.acquireTimeoutSeconds = requirePositiveSeconds("MYSQL_POOL_ACQUIRE_TIMEOUT_SECONDS",
                    v.get("acquire_timeout_seconds"));
        }
        if (v.containsKey("connect_timeout_seconds")) {
            t.connectTimeoutSeconds = requirePositiveSeconds("MYSQL_POOL_CONNECT_TIMEOUT_SECONDS",
                    v.get("connect_timeout_seconds"));
        }
        if (t.size > 0 && t.minSize > t.size) {
            throw new SettingsError("MYSQL_POOL_MIN (%d) must be <= MYSQL_POOL_SIZE (%d)"
                    .formatted(t.minSize, t.size));
        }
    }

    /** 整数列表解析（逗号或 JSON 数组；空串 -> 空列表；非整数响亮失败）。 */
    private static List<Integer> parseIntList(String value, String fieldName) {
        if (value == null) {
            return List.of();
        }
        String text = value.strip();
        if (text.isEmpty()) {
            return List.of();
        }
        List<String> rawItems = new ArrayList<>();
        if (text.startsWith("[")) {
            if (!text.endsWith("]")) {
                throw new SettingsError("%s JSON array is invalid: '%s'".formatted(fieldName, text));
            }
            String inner = text.substring(1, text.length() - 1).strip();
            if (!inner.isEmpty()) {
                for (String part : inner.split(",")) {
                    rawItems.add(part.strip());
                }
            }
        } else {
            for (String part : text.split(",")) {
                if (!part.strip().isEmpty()) {
                    rawItems.add(part.strip());
                }
            }
        }
        List<Integer> out = new ArrayList<>();
        for (String item : rawItems) {
            try {
                out.add(Integer.parseInt(item));
            } catch (NumberFormatException e) {
                throw new SettingsError("%s must be a list of integers: '%s'".formatted(fieldName, value));
            }
        }
        return List.copyOf(out);
    }

    private static void applyMcp(Settings s, Map<String, String> v) {
        McpSettings t = s.mcp;
        if (v.containsKey("enabled")) t.enabled = requireBool("enabled", v.get("enabled"));
        if (v.containsKey("servers_json")) t.serversJson = v.get("servers_json");
    }

    // ── 校验后的整体收敛 + 快速失败 ──────────────────────────────────

    private void ensureValid() {
        if (agentModules.isEmpty()) {
            throw new SettingsError("AGENT_MODULES must not be empty");
        }
        java.util.Set<String> seenModules = new java.util.HashSet<>();
        java.util.Set<String> duplicateModules = new java.util.TreeSet<>();
        for (String name : agentModules) {
            if (!seenModules.add(name)) {
                duplicateModules.add(name);
            }
        }
        if (!duplicateModules.isEmpty()) {
            throw new SettingsError("AGENT_MODULES contains duplicates: " + duplicateModules);
        }
        if (!"deepseek".equals(llm.provider)
                && "https://api.deepseek.com/v1".equals(llm.baseUrl)) {
            throw new SettingsError(
                    "LLM_PROVIDER='" + llm.provider + "' requires an explicit LLM_BASE_URL "
                            + "(default base_url belongs to deepseek)");
        }
        if (agentModulePackages.isEmpty()) {
            throw new SettingsError("AGENT_MODULE_PACKAGES must list at least one package");
        }
        for (String pkg : agentModulePackages) {
            if (!pkg.matches("^[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)*$")) {
                throw new SettingsError("invalid AGENT_MODULE_PACKAGES entries: [%s]".formatted(pkg));
            }
        }
        if (agentRecursionLimit < 1) {
            throw new SettingsError("AGENT_RECURSION_LIMIT must be >= 1, got %d".formatted(agentRecursionLimit));
        }
        if (agentToolLoopThreshold < 0) {
            throw new SettingsError(
                    "AGENT_TOOL_LOOP_THRESHOLD must be >= 0 (0 = disabled), got %d".formatted(agentToolLoopThreshold));
        }
        if (!KNOWN_ENVIRONMENTS.contains(env)) {
            throw new SettingsError("unknown ENV '%s'; expected one of %s".formatted(env, sorted(KNOWN_ENVIRONMENTS)));
        }
        // #103：TOOLKIT_ENABLED 名单校验前移到配置期（此前在装配期才报）。
        for (String name : toolkit.enabled) {
            if (!KNOWN_TOOLKIT_NAMES.contains(name)) {
                throw new SettingsError("unknown TOOLKIT_ENABLED entry '" + name + "'; known toolkit tools: "
                        + KNOWN_TOOLKIT_NAMES);
            }
        }
        if (toolkit.toolResultSpillThreshold < 0) {
            throw new SettingsError("TOOL_RESULT_SPILL_THRESHOLD must be >= 0 (0 = disabled), got %d"
                    .formatted(toolkit.toolResultSpillThreshold));
        }
        String sandboxProvider = governance.sandboxProvider == null
                ? "noop" : governance.sandboxProvider.trim().toLowerCase(Locale.ROOT);
        if (sandboxProvider.isEmpty()) {
            sandboxProvider = "noop";
        }
        if (!KNOWN_SANDBOX_PROVIDERS.contains(sandboxProvider)) {
            throw new SettingsError("unknown SANDBOX_PROVIDER '%s'; expected one of %s"
                    .formatted(governance.sandboxProvider, sorted(KNOWN_SANDBOX_PROVIDERS)));
        }
        if (!(governance.sandboxTimeoutSeconds > 0)
                || !Double.isFinite(governance.sandboxTimeoutSeconds)) {
            throw new SettingsError("SANDBOX_TIMEOUT_SECONDS must be > 0, got %s"
                    .formatted(governance.sandboxTimeoutSeconds));
        }
        if (governance.sandboxMemoryMb < 16) {
            throw new SettingsError("SANDBOX_MEMORY_MB must be >= 16, got %d"
                    .formatted(governance.sandboxMemoryMb));
        }
        if (!(governance.sandboxCpus > 0) || !Double.isFinite(governance.sandboxCpus)) {
            throw new SettingsError("SANDBOX_CPUS must be > 0, got %s"
                    .formatted(governance.sandboxCpus));
        }
    }

    /**
     * 在配置错误时快速失败（安全项对所有环境生效，其余限 production）。
     * production 要求真实的 API key；没有它启动会让服务陷入静默损坏的
     * 状态（SEC-C2）。
     */
    public void ensureProductionReady() {
        if (corsOrigins.contains("*")) {
            throw new SettingsError(
                    "CORS_ORIGINS=\"*\" is not allowed (in any environment): a wildcard "
                            + "origin lets any site call the invoke endpoint on the user's behalf");
        }
        if (!"production".equals(env)) {
            return;
        }
        if (llm.apiKey.isBlank()) {
            throw new SettingsError(
                    "LLM_API_KEY is required in production (ENV=production); "
                            + "refusing to start with an empty key");
        }
        if (memory.enabled && memory.authSecret.isBlank()) {
            throw new SettingsError(
                    "MEMORY_AUTH_SECRET is required in production when MEMORY_ENABLED=true: "
                            + "memory isolation is enforced via signed X-User-Id "
                            + "(clients must send X-User-Sig = HMAC-SHA256("
                            + "user_id\\ntimestamp\\nnonce, secret))");
        }
        if (rateLimitPerMinute < 1) {
            // #78：多用户硬前提——无限流时单个用户可无限并发 invoke（LLM
            // 成本与线程资源无保护）。production 拒绝隐式放开；本机开发
            // （0 = 不限）不受影响。
            throw new SettingsError(
                    "RATE_LIMIT_PER_MINUTE is required in production (>=1, per-user token bucket): "
                            + "unlimited per-user invoke concurrency exposes LLM cost and thread "
                            + "resources without protection; local development may set 0 explicitly");
        }
        if ("mysql".equals(checkpointer.backend)) {
            List<String> missing = new ArrayList<>();
            if (checkpointer.mysqlUser.strip().isEmpty()) missing.add("CHECKPOINTER_MYSQL_USER");
            if (checkpointer.mysqlDatabase.strip().isEmpty()) missing.add("CHECKPOINTER_MYSQL_DATABASE");
            if (checkpointer.mysqlPassword.isBlank()) missing.add("CHECKPOINTER_MYSQL_PASSWORD");
            if (!missing.isEmpty()) {
                throw new SettingsError("%s required in production with CHECKPOINTER_BACKEND=mysql"
                        .formatted(String.join(", ", missing)));
            }
            if ("agent".equals(checkpointer.mysqlPassword.value())) {
                throw new SettingsError(
                        "CHECKPOINTER_MYSQL_PASSWORD must not be the placeholder value in production "
                                + "(ENV=production) with CHECKPOINTER_BACKEND=mysql; set a real password");
            }
        }
        // 日志外送队列（ADR-015）：启用时不得沿用仓库自带的占位密码
        // （有效密码 = LOG_QUEUE_PASSWORD，为空则取 URL 内嵌的）。比对结果
        // 只决定通过与否，报错里不出现密码本身。
        if (logQueue.enabled && "agentbase".equals(logQueue.effectivePassword())) {
            throw new SettingsError(
                    "LOG_QUEUE_PASSWORD must not be the placeholder value in production "
                            + "(ENV=production) when LOG_QUEUE_ENABLED=true; set a real password "
                            + "that matches the broker's");
        }
        validateProductionAuth();
        if (toolkit.enabled.contains("python_repl")) {
            String provider = governance.sandboxProvider == null
                    ? "noop" : governance.sandboxProvider.trim().toLowerCase(Locale.ROOT);
            if (provider.isEmpty() || "noop".equals(provider)) {
                throw new SettingsError(
                        "TOOLKIT_ENABLED includes python_repl but SANDBOX_PROVIDER=noop in production; "
                                + "set SANDBOX_PROVIDER=process|docker (noop rejects EXEC tools)");
            }
        }
    }

    /**
     * 生产认证配置守卫（P0-5）：AUTH_MODE 必须可识别；api_key 必须有至少
     * 一个非空合法密钥；jwt 必须配置 HS 密钥或合法 JWKS URL。错误信息只
     * 指路变量名，不回显密钥内容。
     */
    private void validateProductionAuth() {
        String mode = governance.authMode == null ? "" : governance.authMode.trim().toLowerCase(Locale.ROOT);
        if (mode.isEmpty()) {
            mode = "hmac";
        }
        switch (mode) {
            case "hmac" -> { /* HMAC 密钥要求见 MEMORY_AUTH_SECRET 守卫 */ }
            case "api_key", "api-key" -> validateProductionApiKeys();
            case "jwt" -> validateProductionJwt();
            default -> throw new SettingsError(
                    "AUTH_MODE must be one of hmac, api_key, jwt in production; got '"
                            + governance.authMode + "'");
        }
    }

    private void validateProductionApiKeys() {
        String raw = governance.apiKeysJson == null ? "" : governance.apiKeysJson.trim();
        if (raw.isEmpty()) {
            throw new SettingsError(
                    "AUTH_API_KEYS is required in production when AUTH_MODE=api_key; "
                            + "configure at least one non-empty API key");
        }
        com.fasterxml.jackson.databind.JsonNode root;
        try {
            root = new com.fasterxml.jackson.databind.ObjectMapper().readTree(raw);
        } catch (Exception e) {
            throw new SettingsError(
                    "AUTH_API_KEYS must be valid JSON in production when AUTH_MODE=api_key");
        }
        int count = 0;
        if (root.isObject()) {
            var fields = root.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                if (entry.getKey() == null || entry.getKey().isBlank() || !entry.getValue().isObject()) {
                    throw new SettingsError(
                            "AUTH_API_KEYS entries must be objects with non-empty keys in production");
                }
                count++;
            }
        } else if (root.isArray()) {
            for (com.fasterxml.jackson.databind.JsonNode node : root) {
                if (!node.isObject() || node.path("key").asText("").isBlank()) {
                    throw new SettingsError(
                            "AUTH_API_KEYS array entries must be objects with a non-empty key in production");
                }
                count++;
            }
        } else {
            throw new SettingsError(
                    "AUTH_API_KEYS must be a JSON object or array in production when AUTH_MODE=api_key");
        }
        if (count == 0) {
            throw new SettingsError(
                    "AUTH_API_KEYS must contain at least one non-empty API key in production");
        }
    }

    private void validateProductionJwt() {
        boolean hasSecret = governance.jwtSecret != null && !governance.jwtSecret.isBlank();
        String jwksUrl = governance.jwtJwksUrl == null ? "" : governance.jwtJwksUrl.trim();
        if (!hasSecret && jwksUrl.isEmpty()) {
            throw new SettingsError(
                    "AUTH_JWT_SECRET or AUTH_JWT_JWKS_URL is required in production when AUTH_MODE=jwt");
        }
        if (!jwksUrl.isEmpty()) {
            try {
                URI uri = URI.create(jwksUrl);
                String scheme = uri.getScheme();
                if (scheme == null || uri.getHost() == null
                        || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
                    throw new IllegalArgumentException("unsupported scheme");
                }
            } catch (IllegalArgumentException e) {
                throw new SettingsError(
                        "AUTH_JWT_JWKS_URL must be a valid http(s) URL in production when AUTH_MODE=jwt");
            }
        }
    }

    /** Set 的稳定排序（对应 Python sorted(...) 的展示语义）。 */
    private static List<String> sorted(Set<String> set) {
        return set.stream().sorted().toList();
    }

    // ── .env 文件加载（python-dotenv 兼容的受控子集） ─────────────────

    /**
     * 读取 dotenv 文件：{@code KEY=VALUE} 行；支持 {@code export } 前缀、
     * 单/双引号包裹、行内/整行注释（#）与空行。文件不可读按缺失处理。
     */
    static Map<String, String> readDotEnv(Path path) {
        Map<String, String> out = new LinkedHashMap<>();
        if (!Files.isRegularFile(path)) {
            return out;
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return out; // .env 不可读时按缺失处理
        }
        for (String rawLine : lines) {
            String line = rawLine.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("export ")) {
                line = line.substring("export ".length()).strip();
            }
            int eq = line.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = line.substring(0, eq).strip();
            out.put(key, parseEnvValue(line.substring(eq + 1).strip()));
        }
        return out;
    }

    /**
     * 单个 .env 值的解析（解引号 + 行内注释，#114）：
     * 引号内的 " #" 保留（对齐 python-dotenv）；未加引号的值以 " #"
     * 分隔时截断行内注释（dotenv 常见语义）。引号判定必须在解引号
     * 之前做——先 unquote 再判会作用在已剥引号的值上，守卫失效。
     */
    static String parseEnvValue(String raw) {
        boolean quoted = raw.startsWith("\"") || raw.startsWith("'");
        String value = unquote(raw);
        if (!quoted) {
            int hash = value.indexOf(" #");
            if (hash >= 0) {
                value = value.substring(0, hash).strip();
            }
        }
        return value;
    }

    private static String unquote(String value) {
        if (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                String inner = value.substring(1, value.length() - 1);
                if (first == '"') {
                    // 双引号支持常见的转义对（与 dotenv 语义一致）。
                    return inner.replace("\\n", "\n").replace("\\r", "\r")
                            .replace("\\t", "\t").replace("\\\"", "\"").replace("\\\\", "\\");
                }
                return inner;
            }
        }
        return value;
    }
}
