package io.github.paopaonb666.agentbase.modules.miner.graph;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.graph.GraphBuilder;
import io.github.paopaonb666.agentbase.core.graph.NodeContext;
import io.github.paopaonb666.agentbase.core.tools.AgentTool;
import io.github.paopaonb666.agentbase.extensions.Observability;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * extract 节点（ADR-014 阶段 3）：候选实体 → 结构化记录——对应 Python 侧
 * {@code modules/miner/nodes_extract.py}。
 *
 * <p>扇出策略：节点内有界并发（固定线程池），逐个消费完成——每个候选完成
 * 的瞬间就发进度事件 + 把 record 嵌入旁路任务行落表。外层图恒定 1 个节点
 * 步，recursion_limit 不随候选数膨胀。候选级续跑：节点入口从旁路快照收割
 * 上一轮未提交的候选级抽取结果，{@code /continue} 重放跳过已完成候选。
 *
 * <p>防护与降级：垃圾文本防护（工具提示文本冒充正文）、锚定窗口（超长
 * 正文按姓名/单位命中点取局部）、同 URL 抓取共享、薄记录补源。
 */
public final class MinerExtractNode {

    private static final List<String> THIN_FIELDS = List.of(
            "unit", "year", "category", "research_field", "position", "advisor");
    private static final int THIN_FIELD_COUNT = 1;
    private static final int ANCHOR_TRIGGER_CHARS = 8_000;
    private static final int ANCHOR_WINDOW_CHARS = 3_000;
    private static final int ANCHOR_MAX_HITS = 8;
    private static final String ANCHOR_ELLIPSIS = "\n\n……（中略）……\n\n";
    private static final List<String> JUNK_MARKERS = List.of(
            "未找到相关搜索结果",
            "is temporarily blocked after",
            "tool execution failed",
            "argument validation failed");

    private MinerExtractNode() {}

    static String anchorWindow(String content, String name, String unit, int maxChars) {
        if (content.length() <= ANCHOR_TRIGGER_CHARS) {
            return content.substring(0, Math.min(content.length(), maxChars));
        }
        List<Integer> anchors = new ArrayList<>();
        for (String needle : List.of(name == null ? "" : name, unit == null ? "" : unit)) {
            String trimmed = needle.strip();
            if (trimmed.length() < 2) {
                continue;
            }
            int start = 0;
            for (int hit = 0; hit < ANCHOR_MAX_HITS; hit++) {
                int index = content.indexOf(trimmed, start);
                if (index < 0) {
                    break;
                }
                anchors.add(index);
                start = index + trimmed.length();
            }
        }
        if (anchors.isEmpty()) {
            return content.substring(0, Math.min(content.length(), maxChars));
        }
        anchors.sort(Integer::compareTo);
        List<int[]> spans = new ArrayList<>();
        for (int index : anchors) {
            int low = Math.max(0, index - ANCHOR_WINDOW_CHARS);
            int high = Math.min(content.length(), index + ANCHOR_WINDOW_CHARS);
            if (!spans.isEmpty() && low <= spans.get(spans.size() - 1)[1]) {
                spans.get(spans.size() - 1)[1] = Math.max(spans.get(spans.size() - 1)[1], high);
            } else {
                spans.add(new int[]{low, high});
            }
        }
        List<String> parts = new ArrayList<>(spans.size());
        for (int[] span : spans) {
            parts.add(content.substring(span[0], span[1]));
        }
        String merged = String.join(ANCHOR_ELLIPSIS, parts);
        return merged.substring(0, Math.min(merged.length(), ANCHOR_TRIGGER_CHARS));
    }

    static boolean isJunkContent(String content) {
        if (content == null || content.isEmpty()) {
            return false;
        }
        String head = content.strip();
        head = head.substring(0, Math.min(head.length(), 300));
        for (String marker : JUNK_MARKERS) {
            if (head.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    static int thinFieldCount(Map<String, Object> data) {
        int count = 0;
        for (String key : THIN_FIELDS) {
            if (!MinerState.str(data, key).strip().isEmpty()) {
                count++;
            }
        }
        return count;
    }

    private static Map<String, Object> copyCandidate(Map<String, Object> candidate,
                                                     Map<String, Object> overrides) {
        Map<String, Object> out = new LinkedHashMap<>(candidate);
        out.putAll(overrides);
        return out;
    }

    private static Map<String, Object> asMap(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : map.entrySet()) {
            out.put(String.valueOf(e.getKey()), e.getValue());
        }
        return out;
    }

    private record Harvest(List<Map<String, Object>> records, Set<Integer> ids) {}

    private static Harvest harvestProgress(AgentModule.ModuleContext ctx, NodeContext nodeCtx,
                                           List<Map<String, Object>> candidates) {
        AgentModule.PlanStorePort store = ctx.planStore();
        if (store == null || candidates.isEmpty()) {
            return new Harvest(List.of(), Set.of());
        }
        String threadId = nodeCtx.config().threadId();
        if (io.github.paopaonb666.agentbase.core.ThreadId.tryParse(threadId) == null) {
            return new Harvest(List.of(), Set.of());
        }
        Map<String, Object> stored;
        try {
            stored = store.getPlan(threadId);
        } catch (Exception e) {
            return new Harvest(List.of(), Set.of());
        }
        if (stored == null) {
            return new Harvest(List.of(), Set.of());
        }
        Set<Integer> validIds = new HashSet<>();
        for (Map<String, Object> candidate : candidates) {
            validIds.add(MinerState.intOf(candidate, "id"));
        }
        List<Map<String, Object>> harvested = new ArrayList<>();
        Set<Integer> ids = new HashSet<>();
        Object tasksRaw = stored.get("tasks");
        if (tasksRaw instanceof List<?> rows) {
            for (Object rowRaw : rows) {
                Map<String, Object> row = asMap(rowRaw);
                if (row == null) {
                    continue;
                }
                Map<String, Object> record = asMap(row.get("record"));
                if (record == null) {
                    continue;
                }
                Object cidRaw = record.get("candidate_id");
                if (!(cidRaw instanceof Number number)) {
                    continue;
                }
                int cid = number.intValue();
                if (validIds.contains(cid) && !ids.contains(cid)) {
                    harvested.add(record);
                    ids.add(cid);
                }
            }
        }
        return new Harvest(harvested, ids);
    }

    private record ExtractResult(Map<String, Object> candidate,
                                 Map<String, Object> record, String error) {}

    private record ContentResult(String content, String degradeNote) {}

    public static GraphBuilder.Node make(AgentModule.ModuleContext ctx) {
        List<AgentTool> pool = ctx.tools();
        boolean hasFetch = MinerDiscoverNode.hasTool(pool, ctx.settings().miner.fetchToolName);
        boolean hasSearch = MinerDiscoverNode.hasTool(pool, "web_search");
        String fetchToolName = ctx.settings().miner.fetchToolName;
        int fetchMaxChars = ctx.settings().miner.fetchMaxChars;
        int concurrency = ctx.settings().miner.extractConcurrency;
        boolean thinRetry = ctx.settings().miner.thinExtractRetry;

        return (state, nodeCtx) -> {
            List<Map<String, Object>> candidates = MinerState.candidates(state);
            List<Map<String, Object>> existing = new ArrayList<>(MinerState.records(state));
            List<String> errors = new ArrayList<>(MinerState.errors(state));
            if (candidates.isEmpty()) {
                Map<String, Object> update = new LinkedHashMap<>();
                update.put(MinerState.CANDIDATES, candidates);
                update.put(MinerState.RECORDS, existing);
                update.put(MinerState.ERRORS, errors);
                update.put(MinerState.STAGE, MinerState.STAGE_MERGE);
                update.put(MinerState.CONTINUE_RUN, false);
                return update;
            }
            Harvest harvest = harvestProgress(ctx, nodeCtx, candidates);
            Set<String> seen = new HashSet<>();
            for (Map<String, Object> record : existing) {
                seen.add(key(record));
            }
            for (Map<String, Object> record : harvest.records()) {
                if (!seen.contains(key(record))) {
                    existing.add(record);
                }
            }
            List<Map<String, Object>> records = new ArrayList<>(existing);
            Set<String> doneNames = new HashSet<>();
            for (Map<String, Object> record : existing) {
                doneNames.add(key(record));
            }
            Map<String, Map<String, Object>> recordsByCid = new LinkedHashMap<>();
            for (Map<String, Object> record : harvest.records()) {
                recordsByCid.put(String.valueOf(record.get("candidate_id")), record);
            }
            List<Map<String, Object>> working = new ArrayList<>();
            for (Map<String, Object> candidate : candidates) {
                working.add(new LinkedHashMap<>(candidate));
            }

            AtomicInteger threadSeq = new AtomicInteger();
            ThreadFactory threadFactory = runnable -> {
                Thread thread = new Thread(runnable,
                        "miner-extract-" + threadSeq.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            };
            int poolSize = Math.max(1, Math.min(concurrency, candidates.size()));
            ExecutorService extractPool = Executors.newFixedThreadPool(poolSize, threadFactory);
            ExecutorService fetchPool = Executors.newCachedThreadPool(threadFactory);
            Map<String, Future<String>> fetchCache = new ConcurrentHashMap<>();
            ExecutorCompletionService<ExtractResult> completion =
                    new ExecutorCompletionService<>(extractPool);
            List<Future<ExtractResult>> futures = new ArrayList<>();
            Map<Future<ExtractResult>, Integer> posByFuture = new java.util.IdentityHashMap<>();
            Set<Integer> absorbed = new HashSet<>();
            List<Map<String, Object>> lastRows = null;
            try {
                for (int i = 0; i < candidates.size(); i++) {
                    Map<String, Object> candidate = candidates.get(i);
                    String candidateKey = key(candidate);
                    int cid = MinerState.intOf(candidate, "id");
                    boolean skip = MinerState.DONE.equals(MinerState.str(candidate, "status"))
                            || doneNames.contains(candidateKey)
                            || harvest.ids().contains(cid);
                    if (!skip) {
                        doneNames.add(candidateKey);
                    }
                    final int pos = i;
                    Future<ExtractResult> future = completion.submit(Observability.wrapCallable(() -> {
                        if (skip) {
                            return new ExtractResult(candidate, null, null);
                        }
                        try {
                            return extractOne(ctx, nodeCtx, candidate, fetchToolName, hasFetch,
                                    hasSearch, fetchMaxChars, thinRetry, fetchCache, fetchPool);
                        } catch (CancellationException e) {
                            throw e;
                        } catch (Exception e) {
                            String message = e.getMessage() == null ? e.toString() : e.getMessage();
                            return new ExtractResult(
                                    copyCandidate(candidate, Map.of(
                                            "status", MinerState.FAILED,
                                            "note", "抽取失败: " + trunc(message, 120))),
                                    null, trunc(message, 200));
                        }
                    }));
                    futures.add(future);
                    posByFuture.put(future, pos);
                }

                Throwable aborted = null;
                int completed = 0;
                while (completed < futures.size() && aborted == null) {
                    if (nodeCtx.cancelled() || Thread.currentThread().isInterrupted()) {
                        aborted = new CancellationException("miner extract cancelled");
                        break;
                    }
                    Future<ExtractResult> future;
                    try {
                        future = completion.take();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        aborted = new CancellationException("miner extract interrupted");
                        break;
                    }
                    int pos = posByFuture.get(future);
                    ExtractResult result;
                    try {
                        result = future.get();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        aborted = new CancellationException("miner extract interrupted");
                        break;
                    } catch (ExecutionException e) {
                        Throwable cause = e.getCause() == null ? e : e.getCause();
                        if (cause instanceof CancellationException cancellation) {
                            aborted = cancellation;
                            break;
                        }
                        Map<String, Object> candidate = working.get(pos);
                        String message = cause.getMessage() == null
                                ? cause.toString() : cause.getMessage();
                        result = new ExtractResult(
                                copyCandidate(candidate, Map.of(
                                        "status", MinerState.FAILED,
                                        "note", "抽取失败: " + trunc(message, 120))),
                                null, trunc(message, 200));
                    } catch (CancellationException e) {
                        aborted = e;
                        break;
                    }
                    lastRows = absorb(pos, result, working, records, recordsByCid, errors,
                            absorbed);
                    completed++;
                    int doneCount = countDone(working);
                    MinerStreaming.emitPlan(nodeCtx, lastRows, "progress",
                            "抽取进度 " + doneCount + "/" + working.size());
                    MinerPersist.persistMining(ctx, nodeCtx, lastRows, doneCount);
                }
                if (aborted != null) {
                    cancelAll(futures);
                    for (Future<ExtractResult> future : futures) {
                        if (future.isDone() && !future.isCancelled()) {
                            try {
                                ExtractResult result = future.get();
                                lastRows = absorb(posByFuture.get(future), result, working,
                                        records, recordsByCid, errors, absorbed);
                            } catch (Exception ignored) {
                                // 已完成但结果不可读：忽略，保持已落表快照。
                            }
                        }
                    }
                    if (lastRows != null) {
                        int doneCount = countDone(working);
                        MinerStreaming.emitPlan(nodeCtx, lastRows, "progress",
                                "抽取中止（已落表 " + doneCount + "）");
                        MinerPersist.persistMining(ctx, nodeCtx, lastRows, doneCount);
                    }
                    if (aborted instanceof CancellationException cancellation) {
                        throw cancellation;
                    }
                    if (aborted instanceof RuntimeException runtime) {
                        throw runtime;
                    }
                    if (aborted instanceof Error error) {
                        throw error;
                    }
                    throw new IllegalStateException(aborted);
                }
                if (lastRows != null) {
                    int doneCount = countDone(working);
                    MinerStreaming.emitPlan(nodeCtx, lastRows, "progress",
                            "抽取完成 " + doneCount + "/" + working.size());
                    MinerPersist.persistMining(ctx, nodeCtx, lastRows, doneCount);
                }
            } finally {
                cancelAll(futures);
                for (Future<String> task : fetchCache.values()) {
                    if (!task.isDone()) {
                        task.cancel(true);
                    }
                }
                extractPool.shutdownNow();
                fetchPool.shutdownNow();
            }
            Map<String, Object> update = new LinkedHashMap<>();
            update.put(MinerState.CANDIDATES, working);
            update.put(MinerState.RECORDS, records);
            update.put(MinerState.ERRORS, errors);
            update.put(MinerState.STAGE, MinerState.STAGE_MERGE);
            update.put(MinerState.CONTINUE_RUN, false);
            return update;
        };
    }

    private static void cancelAll(List<Future<ExtractResult>> futures) {
        for (Future<ExtractResult> future : futures) {
            if (!future.isDone()) {
                future.cancel(true);
            }
        }
    }

    private static int countDone(List<Map<String, Object>> working) {
        int count = 0;
        for (Map<String, Object> candidate : working) {
            if (MinerState.DONE.equals(MinerState.str(candidate, "status"))) {
                count++;
            }
        }
        return count;
    }

    private static List<Map<String, Object>> absorb(int pos, ExtractResult result,
                                                    List<Map<String, Object>> working,
                                                    List<Map<String, Object>> records,
                                                    Map<String, Map<String, Object>> recordsByCid,
                                                    List<String> errors,
                                                    Set<Integer> absorbed) {
        if (absorbed.add(pos)) {
            working.set(pos, result.candidate());
            if (result.record() != null) {
                records.add(result.record());
                recordsByCid.put(String.valueOf(result.record().get("candidate_id")),
                        result.record());
            }
            if (result.error() != null && !result.error().isEmpty()) {
                errors.add(MinerState.str(result.candidate(), "name") + ": " + result.error());
            }
        }
        List<Map<String, Object>> rows = MinerStreaming.displayTasks(
                working, true, false, false);
        for (Map<String, Object> row : rows) {
            Map<String, Object> completed = recordsByCid.get(String.valueOf(row.get("candidate_id")));
            if (completed != null) {
                row.put("record", completed);
            }
        }
        return rows;
    }

    private static String key(Map<String, Object> item) {
        return MinerState.str(item, "name") + "\n" + MinerState.str(item, "source_url");
    }

    private static ExtractResult extractOne(AgentModule.ModuleContext ctx, NodeContext nodeCtx,
                                            Map<String, Object> candidate, String fetchToolName,
                                            boolean hasFetch, boolean hasSearch, int fetchMaxChars,
                                            boolean thinRetry,
                                            Map<String, Future<String>> fetchCache,
                                            ExecutorService fetchPool) {
        String url = MinerState.str(candidate, "source_url");
        if (url.isEmpty()) {
            return new ExtractResult(
                    copyCandidate(candidate, Map.of(
                            "status", MinerState.FAILED, "note", "无来源链接")),
                    null, null);
        }
        String name = MinerState.str(candidate, "name");
        String unit = MinerState.str(candidate, "unit");
        String fallbackQuery = (name + " " + unit).strip();
        ContentResult contentResult = extractContent(nodeCtx, url, fallbackQuery, fetchToolName,
                hasFetch, hasSearch, fetchMaxChars, fetchCache, fetchPool);
        String content = contentResult.content();
        String degradeNote = contentResult.degradeNote();
        if (content.strip().isEmpty()) {
            return new ExtractResult(
                    copyCandidate(candidate, Map.of(
                            "status", MinerState.FAILED, "note", "正文与摘要均不可得")),
                    null, degradeNote);
        }
        content = anchorWindow(content, name, unit, fetchMaxChars);
        String prompt = MinerPrompts.extract(name, unit.isEmpty() ? "（无）" : unit, content);
        Map<String, Object> data;
        try {
            JsonNode node = MinerStructured.invoke(ctx, MinerStructured.RECORD_DRAFT_SCHEMA, prompt);
            data = MinerStructured.parseRecordDraft(node);
        } catch (Exception e) {
            String message = e.getMessage() == null ? e.toString() : e.getMessage();
            return new ExtractResult(
                    copyCandidate(candidate, Map.of(
                            "status", MinerState.FAILED,
                            "note", "抽取失败: " + trunc(message, 120))),
                    null, trunc(message, 200));
        }
        data.put("source_url", url);
        data.put("candidate_id", candidate.get("id"));
        String remedyNote = null;
        if (thinRetry && thinFieldCount(data) <= THIN_FIELD_COUNT) {
            Map<String, Object> remediated = remediateThinRecord(ctx, nodeCtx, candidate, data,
                    hasSearch, fetchMaxChars);
            if (remediated != null) {
                data = remediated;
                data.put("source_url", url);
                data.put("candidate_id", candidate.get("id"));
                remedyNote = "首源信息不足，已补搜一次";
            }
        }
        List<String> notes = new ArrayList<>();
        if (degradeNote != null && !degradeNote.isEmpty()) {
            notes.add(degradeNote);
        }
        if (remedyNote != null) {
            notes.add(remedyNote);
        }
        String modelNotes = MinerState.str(data, "notes").strip();
        if (!modelNotes.isEmpty()) {
            notes.add(modelNotes);
        }
        if (!notes.isEmpty()) {
            data.put("notes", String.join("；", notes));
        }
        return new ExtractResult(
                copyCandidate(candidate, Map.of("status", MinerState.DONE)),
                data, degradeNote);
    }

    private static ContentResult extractContent(NodeContext nodeCtx, String url,
                                                String fallbackQuery, String fetchToolName,
                                                boolean hasFetch, boolean hasSearch,
                                                int fetchMaxChars,
                                                Map<String, Future<String>> fetchCache,
                                                ExecutorService fetchPool) {
        String content = "";
        String degradeNote = null;
        if (hasFetch) {
            try {
                String raw = fetchShared(nodeCtx, url, fetchToolName, fetchMaxChars,
                        fetchCache, fetchPool);
                content = raw == null ? "" : raw;
                if (isJunkContent(content)) {
                    degradeNote = "抓取内容为工具提示文本，降级为搜索摘要抽取";
                    content = "";
                }
            } catch (Exception e) {
                String message = e.getMessage() == null ? e.toString() : e.getMessage();
                degradeNote = "正文抓取失败，降级为搜索摘要抽取: " + trunc(message, 120);
            }
        } else {
            degradeNote = "池中无抓取工具，降级为搜索摘要抽取";
        }
        if (content.strip().isEmpty() && hasSearch) {
            try {
                String args = "{\"query\":" + MinerDiscoverNode.jsonString(fallbackQuery)
                        + ",\"max_results\":3}";
                String raw = nodeCtx.callTool("web_search", args);
                if (MinerDiscoverNode.isToolError(raw, "web_search")) {
                    throw new RuntimeException(raw);
                }
                content = MinerDiscoverNode.shrinkSearchSnippets(List.of(raw), 200);
                if (isJunkContent(content)) {
                    content = "";
                }
            } catch (Exception e) {
                String message = e.getMessage() == null ? e.toString() : e.getMessage();
                if (degradeNote != null) {
                    degradeNote += "；摘要回查也失败: " + trunc(message, 80);
                }
            }
        }
        if (content.length() > fetchMaxChars) {
            content = content.substring(0, fetchMaxChars);
        }
        return new ContentResult(content, degradeNote);
    }

    private static String fetchShared(NodeContext nodeCtx, String url, String fetchToolName,
                                      int fetchMaxChars,
                                      Map<String, Future<String>> fetchCache,
                                      ExecutorService fetchPool) throws Exception {
        String key = MinerDiscoverNode.normalizeUrl(url);
        Future<String> task = fetchCache.computeIfAbsent(key, k -> fetchPool.submit(
                Observability.wrapCallable(() -> {
                    String args = "{\"url\":" + MinerDiscoverNode.jsonString(url)
                            + ",\"max_length\":" + fetchMaxChars + "}";
                    String result = nodeCtx.callTool(fetchToolName, args);
                    if (MinerDiscoverNode.isToolError(result, fetchToolName)) {
                        throw new RuntimeException(result);
                    }
                    return result;
                })));
        try {
            return task.get();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            throw new RuntimeException(cause);
        }
    }

    private static Map<String, Object> remediateThinRecord(AgentModule.ModuleContext ctx,
                                                           NodeContext nodeCtx,
                                                           Map<String, Object> candidate,
                                                           Map<String, Object> firstData,
                                                           boolean hasSearch, int fetchMaxChars) {
        if (!hasSearch) {
            return null;
        }
        String name = MinerState.str(candidate, "name");
        String hint = MinerState.str(firstData, "category");
        if (hint.isEmpty()) {
            hint = MinerState.str(firstData, "unit");
        }
        String query = (name + " " + hint + " 简介").strip();
        String raw;
        try {
            String args = "{\"query\":" + MinerDiscoverNode.jsonString(query)
                    + ",\"max_results\":3}";
            raw = nodeCtx.callTool("web_search", args);
        } catch (Exception e) {
            return null;
        }
        if (raw == null || raw.strip().isEmpty() || MinerDiscoverNode.isToolError(raw, "web_search")
                || isJunkContent(raw)) {
            return null;
        }
        String content = raw.length() > fetchMaxChars ? raw.substring(0, fetchMaxChars) : raw;
        String unit = MinerState.str(firstData, "unit");
        if (unit.isEmpty()) {
            unit = MinerState.str(candidate, "unit");
        }
        String prompt = MinerPrompts.extract(name, unit.isEmpty() ? "（无）" : unit, content);
        Map<String, Object> data;
        try {
            JsonNode node = MinerStructured.invoke(ctx, MinerStructured.RECORD_DRAFT_SCHEMA, prompt);
            data = MinerStructured.parseRecordDraft(node);
        } catch (Exception e) {
            return null;
        }
        for (String field : THIN_FIELDS) {
            if (MinerState.str(firstData, field).strip().isEmpty()
                    && !MinerState.str(data, field).strip().isEmpty()) {
                firstData.put(field, data.get(field));
            }
        }
        return firstData;
    }

    private static String trunc(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max);
    }
}
