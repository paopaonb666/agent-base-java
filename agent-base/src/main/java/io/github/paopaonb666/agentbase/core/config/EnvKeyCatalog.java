// 由 scripts/contracts/gen_env_catalog.py 生成；不要手改。
package io.github.paopaonb666.agentbase.core.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 环境变量键清单骨架（W0）。
 *
 * <p>单一事实源为仓库根 {@code .env.example}；本文件与 {@code contracts/env.contract.json}
 * 均由 {@code scripts/contracts/gen_env_catalog.py} 生成/校验，三方键集合必须一致。
 * 本单只提供键清单，不改 {@code Settings} 解析逻辑；W5 将把 Settings 装载改为由
 * 本 catalog 驱动（键 → 字段 + 解析器 + 示例值 + 默认值 + 条件必填），届时本骨架扩展为完整条目。
 */
public final class EnvKeyCatalog {

    /** 一个环境变量键及其所属分节（按 .env.example 出现顺序）。 */
    public record Entry(String key, String section) {}

    /** 全部键（按 .env.example 出现顺序；W5 改为带解析器的完整条目）。 */
    public static final List<Entry> ENTRIES = List.of(
            new Entry("AGENT_MODULES", "模块"),
            new Entry("AGENT_RECURSION_LIMIT", "Agent 循环"),
            new Entry("AGENT_HANDOFF_MAX_PER_RUN", "Agent 循环"),
            new Entry("AGENT_TOOL_LOOP_THRESHOLD", "Agent 循环"),
            new Entry("PLANNER_MAX_SUBTASKS", "Planner（任务规划模块，M9）"),
            new Entry("PLANNER_SUBTASK_TOOL_ROUNDS", "Planner（任务规划模块，M9）"),
            new Entry("PLANNER_MAX_REPLANS", "Planner（任务规划模块，M9）"),
            new Entry("PLANNER_MIN_SUMMARY_CHARS", "Planner（任务规划模块，M9）"),
            new Entry("PLANNER_VERDICT", "Planner（任务规划模块，M9）"),
            new Entry("TASK_ROUTING_ENABLED", "长任务路由（ADR-014 决策 9）"),
            new Entry("CORS_ORIGINS", "服务（CORS）"),
            new Entry("RATE_LIMIT_PER_MINUTE", "服务（CORS）"),
            new Entry("RATE_LIMIT_ENABLED", "限流（WP1，默认关闭）"),
            new Entry("RATE_LIMIT_REQUESTS_PER_MINUTE", "限流（WP1，默认关闭）"),
            new Entry("RATE_LIMIT_BURST", "限流（WP1，默认关闭）"),
            new Entry("RATE_LIMIT_FAIL_OPEN", "限流（WP1，默认关闭）"),
            new Entry("RATE_LIMIT_PROTECTED_PREFIXES", "限流（WP1，默认关闭）"),
            new Entry("IDEMPOTENCY_ENABLED", "幂等键（WP1，默认关闭）"),
            new Entry("IDEMPOTENCY_TTL_SECONDS", "幂等键（WP1，默认关闭）"),
            new Entry("IDEMPOTENCY_PROTECTED_PREFIXES", "幂等键（WP1，默认关闭）"),
            new Entry("AGENT_RUN_CONCURRENCY", "幂等键（WP1，默认关闭）"),
            new Entry("AGENT_SSE_TIMEOUT_SECONDS", "幂等键（WP1，默认关闭）"),
            new Entry("LLM_PROVIDER", "LLM provider（openai 兼容）"),
            new Entry("LLM_API_KEY", "LLM provider（openai 兼容）"),
            new Entry("LLM_BASE_URL", "LLM provider（openai 兼容）"),
            new Entry("LLM_MODEL", "LLM provider（openai 兼容）"),
            new Entry("LLM_REQUEST_TIMEOUT_SECONDS", "LLM provider（openai 兼容）"),
            new Entry("LLM_TOKEN_FACTOR", "LLM provider（openai 兼容）"),
            new Entry("LLM_FAST_TOKEN_FACTOR", "LLM provider（openai 兼容）"),
            new Entry("LLM_MAIN_RETRIES", "LLM provider（openai 兼容）"),
            new Entry("LLM_MAIN_CONCURRENCY", "LLM provider（openai 兼容）"),
            new Entry("LLM_STREAM_IDLE_SECONDS", "LLM provider（openai 兼容）"),
            new Entry("LLM_CIRCUIT_FAILURE_THRESHOLD", "LLM provider（openai 兼容）"),
            new Entry("LLM_CIRCUIT_COOLDOWN_SECONDS", "LLM provider（openai 兼容）"),
            new Entry("LLM_MAX_CONTEXT_TOKENS", "LLM provider（openai 兼容）"),
            new Entry("LLM_MAX_CONCURRENCY", "LLM provider（openai 兼容）"),
            new Entry("LLM_FAST_API_KEY", "LLM 快速档（免费/低价模型吃批量任务）"),
            new Entry("LLM_FAST_BASE_URL", "LLM 快速档（免费/低价模型吃批量任务）"),
            new Entry("LLM_FAST_MODEL", "LLM 快速档（免费/低价模型吃批量任务）"),
            new Entry("LLM_FAST_CONCURRENCY", "LLM 快速档（免费/低价模型吃批量任务）"),
            new Entry("LLM_FAST_MAX_CONTEXT_TOKENS", "LLM 快速档（免费/低价模型吃批量任务）"),
            new Entry("MCP_ENABLED", "MCP 工具来源（可选）"),
            new Entry("MCP_SERVERS_JSON", "MCP 工具来源（可选）"),
            new Entry("CHECKPOINTER_BACKEND", "对话状态（checkpointer）"),
            new Entry("CHECKPOINTER_MYSQL_HOST", "对话状态（checkpointer）"),
            new Entry("CHECKPOINTER_MYSQL_PORT", "对话状态（checkpointer）"),
            new Entry("CHECKPOINTER_MYSQL_USER", "对话状态（checkpointer）"),
            new Entry("CHECKPOINTER_MYSQL_PASSWORD", "对话状态（checkpointer）"),
            new Entry("CHECKPOINTER_MYSQL_DATABASE", "对话状态（checkpointer）"),
            new Entry("REDIS_ENABLED", "共享状态服务（Redis；ADR-012）"),
            new Entry("REDIS_URL", "共享状态服务（Redis；ADR-012）"),
            new Entry("REDIS_PASSWORD", "共享状态服务（Redis；ADR-012）"),
            new Entry("REDIS_SOCKET_TIMEOUT_SECONDS", "共享状态服务（Redis；ADR-012）"),
            new Entry("REDIS_POOL_MAX_CONNECTIONS", "共享状态服务（Redis；ADR-012）"),
            new Entry("REDIS_KEY_PREFIX", "共享状态服务（Redis；ADR-012）"),
            new Entry("REDIS_LOCK_TTL_SECONDS", "共享状态服务（Redis；ADR-012）"),
            new Entry("REDIS_LOCK_ACQUIRE_TIMEOUT_SECONDS", "共享状态服务（Redis；ADR-012）"),
            new Entry("REDIS_SNAPSHOT_TTL_SECONDS", "共享状态服务（Redis；ADR-012）"),
            new Entry("TOOL_TIMEOUT_SECONDS", "工具池（阶段 3）"),
            new Entry("TOOL_CALL_LOG_ENABLED", "工具池（阶段 3）"),
            new Entry("TOOL_RESULT_UNTRUSTED_MARKER", "工具池（阶段 3）"),
            new Entry("TOOL_RESULT_SPILL_THRESHOLD", "工具池（阶段 3）"),
            new Entry("TOOL_RETRY_ENABLED", "工具韧性层（ADR-009，保守默认、开箱即用）"),
            new Entry("TOOL_RETRY_MAX_ATTEMPTS", "工具韧性层（ADR-009，保守默认、开箱即用）"),
            new Entry("TOOL_RETRY_BACKOFF_BASE_SECONDS", "工具韧性层（ADR-009，保守默认、开箱即用）"),
            new Entry("TOOL_RETRY_BACKOFF_CAP_SECONDS", "工具韧性层（ADR-009，保守默认、开箱即用）"),
            new Entry("TOOL_RETRY_ON_TIMEOUT", "工具韧性层（ADR-009，保守默认、开箱即用）"),
            new Entry("TOOL_BLACKLIST_THRESHOLD", "工具韧性层（ADR-009，保守默认、开箱即用）"),
            new Entry("TOOL_BLACKLIST_COOLDOWN_SECONDS", "工具韧性层（ADR-009，保守默认、开箱即用）"),
            new Entry("TOOL_BLACKLIST_MAX_COOLDOWN_SECONDS", "工具韧性层（ADR-009，保守默认、开箱即用）"),
            new Entry("TOOL_GLOBAL_FAILURE_WINDOW_SECONDS", "工具韧性层（ADR-009，保守默认、开箱即用）"),
            new Entry("TOOL_GLOBAL_FAILURE_BUDGET", "工具韧性层（ADR-009，保守默认、开箱即用）"),
            new Entry("TOOL_ARG_REPAIR_MAX_ATTEMPTS", "工具韧性层（ADR-009，保守默认、开箱即用）"),
            new Entry("TOOL_ROUTING_ENABLED", "向量工具路由（ADR-010，默认关）"),
            new Entry("TOOL_ROUTING_TOP_K", "向量工具路由（ADR-010，默认关）"),
            new Entry("TOOL_ROUTING_RECENT_ROUNDS", "向量工具路由（ADR-010，默认关）"),
            new Entry("TOOL_FEWSHOT_ENABLED", "工具 few-shot（ADR-011，默认关）"),
            new Entry("TOOL_FEWSHOT_TOP_N", "工具 few-shot（ADR-011，默认关）"),
            new Entry("TOOL_FEWSHOT_MIN_SCORE", "工具 few-shot（ADR-011，默认关）"),
            new Entry("TOOL_FEWSHOT_PATH", "工具 few-shot（ADR-011，默认关）"),
            new Entry("TOOLKIT_ENABLED", "工具库（tools/；M1 治理设施）"),
            new Entry("SEARCH_ENGINE_PRIORITY", "网络搜索（tools/search；M3）"),
            new Entry("TAVILY_API_KEY", "网络搜索（tools/search；M3）"),
            new Entry("SEARCH_DDGS_BACKEND", "网络搜索（tools/search；M3）"),
            new Entry("SEARCH_TIMEOUT_SECONDS", "网络搜索（tools/search；M3）"),
            new Entry("SEARCH_CACHE_TTL_SECONDS", "网络搜索（tools/search；M3）"),
            new Entry("DOC_PARSE_MAX_INPUT_BYTES", "文档解析（工具库 tools/parsing；M4 前置）"),
            new Entry("DOC_PARSE_MAX_OUTPUT_CHARS", "文档解析（工具库 tools/parsing；M4 前置）"),
            new Entry("MEMORY_ENABLED", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_EMBEDDING_ENABLED", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_EMBEDDING_BASE_URL", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_EMBEDDING_API_KEY", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_EMBEDDING_MODEL", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_EMBEDDING_DIMS", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_EMBEDDING_BATCH_SIZE", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_EMBEDDING_TIMEOUT_SECONDS", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_EMBEDDING_CACHE_SIZE", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_RECALL_TOP_K", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_RECALL_MIN_SCORE", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_SALIENCE_EXEMPT_THRESHOLD", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_RERANK_ENABLED", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_RERANK_POOL", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_CONTEXT_MAX_CHARS", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_CONTEXT_MAX_TOKENS", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_CONTEXT_SNAPSHOT_MAX", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_COMPACTION_ENABLED", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_COMPACTION_RATIO", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_COMPACTION_KEEP_RECENT_TURNS", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_CONTEXT_BUDGET_SYSTEM_TOKENS", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_CONTEXT_BUDGET_HISTORY_TOKENS", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_CONTEXT_BUDGET_TOOL_RESULT_TOKENS", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_CONTEXT_BUDGET_INJECTION_TOKENS", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_CAPTURE_ENABLED", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_CAPTURE_EVERY_TURNS", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_PIPELINE_PROFILE", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_SUMMARY_ENABLED", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_SUMMARY_TRIGGER_MESSAGES", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_SUMMARY_MIN_NEW_MESSAGES", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_PROFILE_ENABLED", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_EPISODIC_TTL_DAYS", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_TIME_DECAY_HALF_LIFE_DAYS", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_VECTOR_PUSHDOWN", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_BM25_PUSHDOWN", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_EXTRACTION_MAX_INPUT_CHARS", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_EXTRACTION_MAX_MESSAGES", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_AUTH_SECRET", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_AUTH_REPLAY_WINDOW_SECONDS", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_AUTH_REPLAY_CACHE_LIMIT", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_SENSITIVE_CONTENT_FILTER", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_DEDUP_PREFILTER", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_DEDUP_SKIP_COSINE", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_PROFILE_MAX_CHARS", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_MYSQL_POOL_SIZE", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_WEIGHT_VECTOR", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_WEIGHT_KEYWORD", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_WEIGHT_RECENCY", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_WEIGHT_SALIENCE", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_DOC_CHUNK_CHARS", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("MEMORY_DOC_CHUNK_OVERLAP", "记忆系统（agent-base-memory 独立包；M6）"),
            new Entry("RETENTION_ENABLED", "对话保留期清理（默认关闭，默认 dry_run）"),
            new Entry("RETENTION_DRY_RUN", "对话保留期清理（默认关闭，默认 dry_run）"),
            new Entry("RETENTION_MAX_IDLE_DAYS", "对话保留期清理（默认关闭，默认 dry_run）"),
            new Entry("RETENTION_BATCH_SIZE", "对话保留期清理（默认关闭，默认 dry_run）"),
            new Entry("RETENTION_AUDIT_ENABLED", "对话保留期清理（默认关闭，默认 dry_run）"),
            new Entry("RETENTION_AUDIT_DAYS", "对话保留期清理（默认关闭，默认 dry_run）"),
            new Entry("MYSQL_POOL_SIZE", "MySQL 连接池（WP2 统一池工厂）"),
            new Entry("MYSQL_POOL_MIN", "MySQL 连接池（WP2 统一池工厂）"),
            new Entry("MYSQL_POOL_ACQUIRE_TIMEOUT_SECONDS", "MySQL 连接池（WP2 统一池工厂）"),
            new Entry("MYSQL_POOL_CONNECT_TIMEOUT_SECONDS", "MySQL 连接池（WP2 统一池工厂）"),
            new Entry("MYSQL_POOL_CORE_SIZE", "MySQL 连接池（WP2 统一池工厂）"),
            new Entry("MYSQL_POOL_TOOLLOG_SIZE", "MySQL 连接池（WP2 统一池工厂）"),
            new Entry("MYSQL_POOL_MEMORY_SIZE", "MySQL 连接池（WP2 统一池工厂）"),
            new Entry("MYSQL_POOL_FILESTORE_SIZE", "MySQL 连接池（WP2 统一池工厂）"),
            new Entry("SCHEDULER_ENABLED", "进程内事件触发器（ADR-007，默认关闭）"),
            new Entry("SCHEDULER_JOBS_JSON", "进程内事件触发器（ADR-007，默认关闭）"),
            new Entry("ENV", "环境"),
            new Entry("LOG_JSON", "可观测性（可选，由环境开关控制，绝不硬编码）"),
            new Entry("HEALTH_PROBE_MODEL", "可观测性（可选，由环境开关控制，绝不硬编码）"),
            new Entry("LANGSMITH_TRACING", "可观测性（可选，由环境开关控制，绝不硬编码）"),
            new Entry("LANGSMITH_API_KEY", "可观测性（可选，由环境开关控制，绝不硬编码）"),
            new Entry("METRICS_TOKEN", "可观测性（WP4）"),
            new Entry("SLOW_REQUEST_THRESHOLD_SECONDS", "可观测性（WP4）"),
            new Entry("LOG_QUEUE_ENABLED", "日志外送队列（ADR-015，可选，默认关闭）"),
            new Entry("LOG_QUEUE_BACKEND", "日志外送队列（ADR-015，可选，默认关闭）"),
            new Entry("LOG_QUEUE_URL", "日志外送队列（ADR-015，可选，默认关闭）"),
            new Entry("LOG_QUEUE_PASSWORD", "日志外送队列（ADR-015，可选，默认关闭）"),
            new Entry("LOG_QUEUE_EXCHANGE", "日志外送队列（ADR-015，可选，默认关闭）"),
            new Entry("LOG_QUEUE_QUEUE", "日志外送队列（ADR-015，可选，默认关闭）"),
            new Entry("LOG_QUEUE_VHOST", "日志外送队列（ADR-015，可选，默认关闭）"),
            new Entry("LOG_QUEUE_QUEUE_SIZE", "日志外送队列（ADR-015，可选，默认关闭）"),
            new Entry("LOG_QUEUE_BATCH_SIZE", "日志外送队列（ADR-015，可选，默认关闭）"),
            new Entry("LOG_QUEUE_FLUSH_INTERVAL_SECONDS", "日志外送队列（ADR-015，可选，默认关闭）"),
            new Entry("LOG_QUEUE_RECONNECT_MAX_SECONDS", "日志外送队列（ADR-015，可选，默认关闭）"),
            new Entry("LOG_QUEUE_DRAIN_TIMEOUT_SECONDS", "日志外送队列（ADR-015，可选，默认关闭）"),
            new Entry("LOG_QUEUE_RETENTION_DAYS", "日志外送队列（ADR-015，可选，默认关闭）"),
            new Entry("TASK_QUEUE_ENABLED", "异步任务队列（ADR-017，WP3，默认关闭）"),
            new Entry("TASK_QUEUE_BACKEND", "异步任务队列（ADR-017，WP3，默认关闭）"),
            new Entry("TASK_QUEUE_URL", "异步任务队列（ADR-017，WP3，默认关闭）"),
            new Entry("TASK_QUEUE_PASSWORD", "异步任务队列（ADR-017，WP3，默认关闭）"),
            new Entry("TASK_QUEUE_VHOST", "异步任务队列（ADR-017，WP3，默认关闭）"),
            new Entry("TASK_QUEUE_EXCHANGE", "异步任务队列（ADR-017，WP3，默认关闭）"),
            new Entry("TASK_QUEUE_EVENTS_EXCHANGE", "异步任务队列（ADR-017，WP3，默认关闭）"),
            new Entry("TASK_QUEUE_DEAD_LETTER_EXCHANGE", "异步任务队列（ADR-017，WP3，默认关闭）"),
            new Entry("TASK_QUEUE_CAPTURE_QUEUE", "异步任务队列（ADR-017，WP3，默认关闭）"),
            new Entry("TASK_QUEUE_INGEST_QUEUE", "异步任务队列（ADR-017，WP3，默认关闭）"),
            new Entry("TASK_QUEUE_SCHEDULER_QUEUE", "异步任务队列（ADR-017，WP3，默认关闭）"),
            new Entry("TASK_QUEUE_RETENTION_QUEUE", "异步任务队列（ADR-017，WP3，默认关闭）"),
            new Entry("TASK_QUEUE_TASK_TYPES", "异步任务队列（ADR-017，WP3，默认关闭）"),
            new Entry("TASK_QUEUE_RETRY_DELAYS_SECONDS", "异步任务队列（ADR-017，WP3，默认关闭）"),
            new Entry("TASK_QUEUE_MAX_ATTEMPTS", "异步任务队列（ADR-017，WP3，默认关闭）"),
            new Entry("TASK_QUEUE_PREFETCH_COUNT", "异步任务队列（ADR-017，WP3，默认关闭）"),
            new Entry("TASK_QUEUE_TASK_TIMEOUT_SECONDS", "异步任务队列（ADR-017，WP3，默认关闭）"),
            new Entry("TASK_QUEUE_RECONNECT_MAX_SECONDS", "异步任务队列（ADR-017，WP3，默认关闭）"),
            new Entry("TASK_QUEUE_EMBEDDED_WORKER", "异步任务队列（ADR-017，WP3，默认关闭）")
    );

    /** 全部键名集合（保持 .env.example 顺序）。 */
    public static final Set<String> KEYS = Collections.unmodifiableSet(
            new LinkedHashSet<>(ENTRIES.stream().map(Entry::key).toList()));

    /** 按分节分组的键名列表（保持文件顺序）。 */
    public static final Map<String, List<String>> BY_SECTION = buildBySection();

    private EnvKeyCatalog() {}

    private static Map<String, List<String>> buildBySection() {
        Map<String, List<String>> grouped = new LinkedHashMap<>();
        for (Entry entry : ENTRIES) {
            grouped.computeIfAbsent(entry.section(), k -> new ArrayList<>()).add(entry.key());
        }
        Map<String, List<String>> frozen = new LinkedHashMap<>();
        grouped.forEach((k, v) -> frozen.put(k, List.copyOf(v)));
        return Collections.unmodifiableMap(frozen);
    }
}
