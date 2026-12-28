package io.github.paopaonb666.agentbase.extensions.scheduler;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.ThreadDataPurger;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.RunConfig;
import io.github.paopaonb666.agentbase.core.storage.ThreadIndexRecord;
import io.github.paopaonb666.agentbase.core.storage.tree.TreeService;
import io.github.paopaonb666.agentbase.core.text.CharMetrics;
import io.github.paopaonb666.agentbase.extensions.redissvc.RedisService;
import io.github.paopaonb666.agentbase.modules.miner.graph.MinerState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** 内置任务运行器（ADR-007 / ADR-014 / perf B2 / WP2 条目 19）。 */
public final class SchedulerJobs {

    private static final Logger LOG = LoggerFactory.getLogger(SchedulerJobs.class);

    static final String NIGHTLY_LOCK = "lock:nightly_capture";
    static final String MINER_LOCK = "lock:miner_batch";
    static final String THREAD_RETENTION_LOCK = "lock:thread_retention";
    static final String AUDIT_RETENTION_LOCK = "lock:audit_retention";

    private SchedulerJobs() {}

    private static double nowSeconds() {
        return System.currentTimeMillis() / 1000.0;
    }

    private static Map<String, Object> counts(int processed, int skipped, int failed) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("processed", processed);
        out.put("skipped", skipped);
        out.put("failed", failed);
        return out;
    }

    /**
     * 持 Redis 全局锁执行任务体（多实例去重，ADR-012）：抢不到即返回
     * {@code lockedResult}；持锁期间每 TTL/3 心跳续租（compare-and-expire）。
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> withGlobalLock(AgentRuntime rt, String key,
                                                      Supplier<Map<String, Object>> lockedResult,
                                                      Supplier<Map<String, Object>> body) {
        RedisService redis = rt.redis();
        String token = null;
        if (redis != null) {
            token = redis.acquireLock(key, rt.settings().redis.lockTtlSeconds, 0.0);
            if (token == null) {
                LOG.info("scheduler: 全局锁 {} 被持有（其他实例在跑），本实例让位", key);
                return lockedResult.get();
            }
        }
        ScheduledExecutorService heartbeat = null;
        if (redis != null && token != null) {
            long ttl = rt.settings().redis.lockTtlSeconds;
            long intervalMillis = Math.max(1L, ttl / 3L) * 1000L;
            final String lockToken = token;
            heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "scheduler-lock-renew");
                t.setDaemon(true);
                return t;
            });
            heartbeat.scheduleAtFixedRate(() -> {
                try {
                    if (!redis.renewLock(key, lockToken, ttl)) {
                        LOG.warn("scheduler: 锁续租失败（{}，锁已易主）——另一实例可能已接手", key);
                    }
                } catch (RuntimeException e) {
                    LOG.warn("scheduler: 锁续租请求失败（{}，下个心跳重试）", key, e);
                }
            }, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
        }
        try {
            return body.get();
        } finally {
            if (heartbeat != null) {
                heartbeat.shutdownNow();
            }
            if (redis != null && token != null) {
                try {
                    redis.releaseLock(key, token);
                } catch (RuntimeException e) {
                    LOG.warn("scheduler: 全局锁释放失败（{}，TTL 兜底过期）", key, e);
                }
            }
        }
    }

    // ── memory_nightly_capture ──────────────────────────────────────────

    public static Map<String, Object> runMemoryCapture(AgentRuntime rt, List<String> userIds,
                                                       double sinceTs, boolean dryRun) {
        var memory = rt.memory();
        if (memory == null || !memory.captureReady()) {
            LOG.warn("scheduler: 记忆形成管线不可用，memory_nightly_capture 无事可做");
            Map<String, Object> out = counts(0, 0, 0);
            out.put("reason", "pipeline_unavailable");
            return out;
        }
        return withGlobalLock(rt, NIGHTLY_LOCK, () -> {
            Map<String, Object> out = counts(0, 0, 0);
            out.put("reason", "locked");
            return out;
        }, () -> {
            if (rt.threadIndex() == null) {
                throw new IllegalStateException("scheduler: thread_index 未装配，夜间批无法枚举线程");
            }
            int processed = 0;
            int skipped = 0;
            int failed = 0;
            for (String userId : userIds) {
                List<ThreadIndexRecord> entries = rt.threadIndex().listThreadIndexes(userId, null, 500);
                for (ThreadIndexRecord entry : entries) {
                    if (entry.updatedAt() < sinceTs) {
                        skipped++;
                        continue;
                    }
                    if (dryRun) {
                        processed++;
                        continue;
                    }
                    try {
                        String module = entry.module() == null || entry.module().isEmpty()
                                ? "chat" : entry.module();
                        CompiledGraph graph = rt.graph(module);
                        GraphState snapshot = graph.getState(new RunConfig(entry.threadId(), userId,
                                rt.settings().agentRecursionLimit));
                        List<ChatMessage> messages = snapshot == null ? List.of() : snapshot.messages();
                        if (messages.isEmpty()) {
                            skipped++;
                            continue;
                        }
                        Map<String, Object> detail = memory.captureTurn(userId, module,
                                entry.threadId(), messages, true, 0);
                        if (detail == null) {
                            skipped++;
                            continue;
                        }
                        processed++;
                    } catch (Exception e) {
                        failed++;
                        LOG.warn("scheduler: 捕获失败 {}：{}: {}", entry.threadId(),
                                e.getClass().getSimpleName(), e.getMessage());
                    }
                }
            }
            Map<String, Object> summary = counts(processed, skipped, failed);
            LOG.info("scheduler: memory_nightly_capture 完成：{}", summary);
            return summary;
        });
    }

    static Map<String, Object> runMemoryNightlyCapture(AgentRuntime rt, Map<String, Object> params) {
        List<String> userIds = new ArrayList<>();
        Object rawUsers = params.get("user_ids");
        if (rawUsers instanceof List<?> list) {
            for (Object item : list) {
                if (item != null && !String.valueOf(item).strip().isEmpty()) {
                    userIds.add(String.valueOf(item));
                }
            }
        } else {
            userIds.add("default");
        }
        if (userIds.isEmpty()) {
            userIds.add("default");
        }
        double sinceHours = 24.0;
        Object rawHours = params.get("since_hours");
        if (rawHours instanceof Number n) {
            sinceHours = n.doubleValue();
        } else if (rawHours instanceof String s && !s.isBlank()) {
            try {
                sinceHours = Double.parseDouble(s.strip());
            } catch (NumberFormatException ignored) {
                sinceHours = 24.0;
            }
        }
        return runMemoryCapture(rt, userIds, nowSeconds() - sinceHours * 3600.0, false);
    }

    // ── miner_batch ─────────────────────────────────────────────────────

    public static Map<String, Object> runMinerBatch(AgentRuntime rt, List<String> goals,
                                                    String userId) {
        if (!rt.modules().containsKey("miner")) {
            LOG.warn("scheduler: miner 模块未启用，miner_batch 无事可做");
            Map<String, Object> out = counts(0, 0, 0);
            out.put("reason", "miner_disabled");
            return out;
        }
        return withGlobalLock(rt, MINER_LOCK, () -> {
            Map<String, Object> out = counts(0, 0, 0);
            out.put("reason", "locked");
            return out;
        }, () -> {
            CompiledGraph graph = rt.graph("miner");
            int processed = 0;
            int skipped = 0;
            int failed = 0;
            List<String> artifacts = new ArrayList<>();
            for (String raw : goals) {
                String goal = raw == null ? "" : raw.strip();
                if (goal.isEmpty()) {
                    continue;
                }
                String digest = sha1Hex(goal).substring(0, 12);
                String threadId = "miner:batch-" + digest;
                RunConfig config = new RunConfig(threadId, userId,
                        rt.settings().agentRecursionLimit);
                try {
                    GraphState snapshot = graph.getState(config);
                    if (snapshot != null && MinerState.finished(snapshot)) {
                        skipped++;
                        continue;
                    }
                    GraphState finalState = graph.invoke(new GraphState(
                            List.of(UserMessage.from(goal)), Map.of()), config);
                    String last = lastText(finalState);
                    if (last != null) {
                        artifacts.add(last);
                    }
                    processed++;
                } catch (Exception e) {
                    failed++;
                    LOG.warn("scheduler: miner 批跑失败 '{}'：{}: {}",
                            CharMetrics.head(goal, 60), e.getClass().getSimpleName(), e.getMessage());
                }
            }
            Map<String, Object> summary = counts(processed, skipped, failed);
            if (!artifacts.isEmpty()) {
                summary.put("last_report",
                        CharMetrics.head(artifacts.get(artifacts.size() - 1), 500));
            }
            LOG.info("scheduler: miner_batch 完成：{}", summary);
            return summary;
        });
    }

    static Map<String, Object> runMinerBatch(AgentRuntime rt, Map<String, Object> params) {
        List<String> goals = new ArrayList<>();
        Object rawGoals = params.get("goals");
        if (rawGoals instanceof List<?> list) {
            for (Object item : list) {
                if (item != null && !String.valueOf(item).strip().isEmpty()) {
                    goals.add(String.valueOf(item));
                }
            }
        }
        String userId = params.get("user_id") == null ? "default" : String.valueOf(params.get("user_id"));
        if (userId.isBlank()) {
            userId = "default";
        }
        return runMinerBatch(rt, goals, userId);
    }

    private static String lastText(GraphState state) {
        if (state == null || state.messages() == null) {
            return null;
        }
        List<ChatMessage> messages = state.messages();
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof AiMessage ai && ai.text() != null) {
                return ai.text();
            }
        }
        return null;
    }

    private static String sha1Hex(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16))
                        .append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-1 不可用", e);
        }
    }

    // ── thread_retention ────────────────────────────────────────────────

    public static Map<String, Object> runThreadRetention(AgentRuntime rt, boolean forceDryRun) {
        var settings = rt.settings().retention;
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("processed", 0);
        counts.put("skipped", 0);
        counts.put("failed", 0);
        counts.put("dry_run", true);
        if (!settings.enabled) {
            LOG.warn("scheduler: RETENTION_ENABLED=false，thread_retention 不执行（删数据的功能必须显式打开）");
            counts.put("reason", "disabled");
            return counts;
        }
        if (rt.checkpointer() == null || rt.threadIndex() == null) {
            LOG.warn("scheduler: 保留期清理存储未装配，thread_retention 无事可做");
            counts.put("reason", "storage_unavailable");
            return counts;
        }
        boolean dryRun = settings.dryRun || forceDryRun;
        counts.put("dry_run", dryRun);
        return withGlobalLock(rt, THREAD_RETENTION_LOCK, () -> {
            Map<String, Object> locked = new LinkedHashMap<>(counts);
            locked.put("reason", "locked");
            return locked;
        }, () -> {
            double olderThan = nowSeconds() - settings.maxIdleDays * 86400.0;
            List<String> candidates = rt.threadIndex().listIdleThreads(olderThan, settings.batchSize);
            for (String threadId : candidates) {
                ThreadIndexRecord entry;
                try {
                    entry = rt.threadIndex().getThreadIndex(threadId);
                } catch (Exception e) {
                    counts.put("failed", ((Number) counts.get("failed")).intValue() + 1);
                    LOG.warn("scheduler: 保留期清理复核失败 {}：{}: {}", threadId,
                            e.getClass().getSimpleName(), e.getMessage());
                    continue;
                }
                if (entry == null || entry.updatedAt() >= olderThan) {
                    counts.put("skipped", ((Number) counts.get("skipped")).intValue() + 1);
                    continue;
                }
                if (dryRun) {
                    double idleDays = (nowSeconds() - entry.updatedAt()) / 86400.0;
                    LOG.info("thread_retention: [dry-run] 将删除线程 {}（闲置 {} 天，阈值 {} 天）",
                            threadId, String.format(java.util.Locale.ROOT, "%.1f", idleDays),
                            settings.maxIdleDays);
                    counts.put("processed", ((Number) counts.get("processed")).intValue() + 1);
                    continue;
                }
                boolean purged = false;
                try {
                    ThreadDataPurger.purge(rt, threadId);
                    purged = true;
                } catch (TreeService.TreeBusyError e) {
                    counts.put("skipped", ((Number) counts.get("skipped")).intValue() + 1);
                    LOG.info("scheduler: 线程 {} 正有在途写（树锁争用），保留期清理本轮跳过", threadId);
                } catch (Exception e) {
                    counts.put("failed", ((Number) counts.get("failed")).intValue() + 1);
                    LOG.warn("scheduler: 保留期清理失败 {}：{}: {}", threadId,
                            e.getClass().getSimpleName(), e.getMessage());
                }
                if (purged) {
                    counts.put("processed", ((Number) counts.get("processed")).intValue() + 1);
                }
            }
            LOG.info("scheduler: thread_retention 完成：{}", counts);
            return counts;
        });
    }

    static Map<String, Object> runThreadRetention(AgentRuntime rt, Map<String, Object> params) {
        boolean forceDryRun = Boolean.TRUE.equals(params.get("dry_run"))
                || "true".equalsIgnoreCase(String.valueOf(params.get("dry_run")));
        return runThreadRetention(rt, forceDryRun);
    }

    // ── audit_retention ─────────────────────────────────────────────────

    public static Map<String, Object> runAuditRetention(AgentRuntime rt, boolean forceDryRun) {
        var settings = rt.settings().retention;
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("tool_calls", 0);
        counts.put("memory_ops", 0);
        counts.put("memory_versions", 0);
        counts.put("failed", 0);
        counts.put("dry_run", true);
        if (!settings.auditEnabled) {
            LOG.warn("scheduler: RETENTION_AUDIT_ENABLED=false，audit_retention 不执行（删数据的功能必须显式打开）");
            counts.put("reason", "disabled");
            return counts;
        }
        var recorder = rt.toolRecorder();
        var memory = rt.memory();
        if (recorder == null && memory == null) {
            LOG.warn("scheduler: 审计存储未装配，audit_retention 无事可做");
            counts.put("reason", "storage_unavailable");
            return counts;
        }
        boolean dryRun = settings.dryRun || forceDryRun;
        counts.put("dry_run", dryRun);
        double cutoff = nowSeconds() - settings.auditDays * 86400.0;
        return withGlobalLock(rt, AUDIT_RETENTION_LOCK, () -> {
            Map<String, Object> locked = new LinkedHashMap<>(counts);
            locked.put("reason", "locked");
            return locked;
        }, () -> {
            if (dryRun) {
                LOG.info("audit_retention: [dry-run] 将删除早于 {} 天前的审计记录（cutoff={}）",
                        settings.auditDays, String.format(java.util.Locale.ROOT, "%.0f", cutoff));
                counts.put("reason", "dry_run");
                counts.put("cutoff", cutoff);
                return counts;
            }
            if (recorder != null) {
                try {
                    counts.put("tool_calls", (int) recorder.deleteOlderThan(cutoff));
                } catch (Exception e) {
                    counts.put("failed", ((Number) counts.get("failed")).intValue() + 1);
                    LOG.warn("scheduler: 工具审计保留期清理失败", e);
                }
            }
            if (memory != null) {
                try {
                    Map<String, Object> purged = memory.purgeAudit(cutoff);
                    counts.put("memory_ops", ((Number) purged.getOrDefault("memory_ops", 0)).intValue());
                    counts.put("memory_versions",
                            ((Number) purged.getOrDefault("memory_versions", 0)).intValue());
                } catch (Exception e) {
                    counts.put("failed", ((Number) counts.get("failed")).intValue() + 1);
                    LOG.warn("scheduler: 记忆审计保留期清理失败", e);
                }
            }
            LOG.info("scheduler: audit_retention 完成：{}", counts);
            return counts;
        });
    }

    static Map<String, Object> runAuditRetention(AgentRuntime rt, Map<String, Object> params) {
        boolean forceDryRun = Boolean.TRUE.equals(params.get("dry_run"))
                || "true".equalsIgnoreCase(String.valueOf(params.get("dry_run")));
        return runAuditRetention(rt, forceDryRun);
    }
}
