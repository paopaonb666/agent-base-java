package io.github.paopaonb666.agentbase.modules.miner.graph;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.graph.GraphBuilder;
import io.github.paopaonb666.agentbase.core.tools.AgentTool;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * discover 节点（ADR-014 阶段 2）：种子查询 → 候选实体清单——对应 Python 侧
 * {@code modules/miner/nodes_discover.py}。
 *
 * <p>直接调用共享池的 {@code web_search}，聚合各查询的结果摘要后交给结构化
 * 输出生成候选清单。规范化：去重（姓名+单位）、去无来源链接项、截断到
 * {@code miner.maxCandidates}。聚合前预缩（目录 #57）：URL 去重、snippet
 * 截断、标题粗滤全部前置到 LLM 之前。
 */
public final class MinerDiscoverNode {

    private static final int SNIPPETS_MAX_CHARS = 60_000;
    private static final int DISCOVER_SNIPPET_CHARS = 200;
    private static final Pattern NON_PERSON_HINTS =
            Pattern.compile("关于印发|管理办法|实施细则|申报工作的通知");
    private static final String SEARCH_RESULT_HEADER = "以下是从互联网搜索到的相关信息";
    private static final Pattern ENTRY_RE = Pattern.compile("^\\[(\\d+)\\]\\s*(.+)$");
    private static final Pattern ENGINE_SUFFIX =
            Pattern.compile("\\s*\\(来源:\\s*[^)]*\\)\\s*$");

    private MinerDiscoverNode() {}

    static boolean hasTool(List<AgentTool> pool, String name) {
        for (AgentTool tool : pool) {
            if (name.equals(tool.name())) {
                return true;
            }
        }
        return false;
    }

    /** URL 归一（#62 抓取缓存键与 #57 聚合去重共用）：去 fragment 与尾斜杠。 */
    static String normalizeUrl(String url) {
        if (url == null) {
            return "";
        }
        String scheme = "";
        String rest = url;
        int sep = url.indexOf("://");
        if (sep >= 0) {
            scheme = url.substring(0, sep);
            rest = url.substring(sep + 3);
        }
        int slash = rest.indexOf('/');
        String head = slash >= 0 ? rest.substring(0, slash) : rest;
        String tail = slash >= 0 ? rest.substring(slash) : "";
        String normalized = scheme.isEmpty()
                ? url
                : scheme.toLowerCase(Locale.ROOT) + "://" + head.toLowerCase(Locale.ROOT) + tail;
        int hash = normalized.indexOf('#');
        String base = hash >= 0 ? normalized.substring(0, hash) : normalized;
        String fragment = hash >= 0 ? normalized.substring(hash + 1) : "";
        if (fragment.startsWith("/")) {
            return base.isEmpty() ? normalized : stripTrailingSlash(base) + "#" + fragment;
        }
        return stripTrailingSlash(base);
    }

    private static String stripTrailingSlash(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }

    /** 聚合前预缩（目录 #57）：解析搜索渲染 → 紧凑条目。 */
    static String shrinkSearchSnippets(List<String> raws, int snippetChars) {
        List<String> compact = new ArrayList<>();
        Set<String> seenUrls = new HashSet<>();
        List<String> unparsed = new ArrayList<>();
        for (String raw : raws) {
            if (raw == null) {
                continue;
            }
            boolean foundInThisRaw = false;
            String currentTitle = "";
            String currentUrl = "";
            StringBuilder currentSnippet = new StringBuilder();
            for (String line : raw.split("\\R", -1)) {
                String stripped = line.strip();
                if (stripped.isEmpty() || stripped.startsWith(SEARCH_RESULT_HEADER)) {
                    continue;
                }
                Matcher entry = ENTRY_RE.matcher(stripped);
                if (entry.matches()) {
                    if (!currentUrl.isEmpty()) {
                        foundInThisRaw = true;
                        compact.addAll(compactEntry(currentTitle, currentUrl,
                                currentSnippet.toString(), snippetChars, seenUrls));
                    }
                    currentTitle = entry.group(2).strip();
                    currentUrl = "";
                    currentSnippet.setLength(0);
                    continue;
                }
                if (stripped.startsWith("URL:") && !currentTitle.isEmpty()) {
                    currentUrl = stripped.substring(4).strip();
                    continue;
                }
                if (stripped.startsWith("摘要:") && !currentTitle.isEmpty()) {
                    String snippet = stripped.substring(3).strip();
                    snippet = ENGINE_SUFFIX.matcher(snippet).replaceAll("");
                    currentSnippet.setLength(0);
                    currentSnippet.append(snippet);
                    continue;
                }
                if (currentSnippet.length() > 0) {
                    currentSnippet.append(' ');
                }
                currentSnippet.append(stripped);
            }
            if (!currentUrl.isEmpty()) {
                foundInThisRaw = true;
                compact.addAll(compactEntry(currentTitle, currentUrl,
                        currentSnippet.toString(), snippetChars, seenUrls));
            } else if (!foundInThisRaw && !raw.strip().isEmpty()) {
                String trimmed = raw.strip();
                unparsed.add(trimmed.substring(0, Math.min(trimmed.length(), snippetChars * 4)));
            }
        }
        List<String> all = new ArrayList<>(compact);
        all.addAll(unparsed);
        String joined = String.join("\n", all);
        return joined.length() > SNIPPETS_MAX_CHARS ? joined.substring(0, SNIPPETS_MAX_CHARS) : joined;
    }

    private static List<String> compactEntry(String title, String url, String snippet,
                                             int snippetChars, Set<String> seenUrls) {
        String lower = url.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return List.of();
        }
        String key = normalizeUrl(url);
        if (seenUrls.contains(key)) {
            return List.of();
        }
        seenUrls.add(key);
        if (NON_PERSON_HINTS.matcher(title).find()) {
            return List.of();
        }
        String trimmed = snippet.strip();
        if (trimmed.length() > snippetChars) {
            trimmed = trimmed.substring(0, snippetChars);
        }
        return List.of(title + " | " + url + " | " + trimmed);
    }

    /** 模型输出 → 规范化 Candidate 列表：去空、去重、截断。 */
    static List<Map<String, Object>> normalizeCandidates(List<MinerStructured.CandidateDraft> drafts,
                                                         int maxCandidates) {
        Set<String> seen = new HashSet<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (MinerStructured.CandidateDraft draft : drafts) {
            String name = draft.name() == null ? "" : draft.name().strip();
            String url = draft.sourceUrl() == null ? "" : draft.sourceUrl().strip();
            String lower = url.toLowerCase(Locale.ROOT);
            if (name.isEmpty() || (!lower.startsWith("http://") && !lower.startsWith("https://"))) {
                continue;
            }
            if (NON_PERSON_HINTS.matcher(name).find()) {
                continue;
            }
            String unit = draft.unit() == null ? "" : draft.unit().strip();
            String key = name + "|" + unit;
            if (seen.contains(key)) {
                continue;
            }
            seen.add(key);
            out.add(MinerState.newCandidate(out.size() + 1, name, unit, url,
                    MinerState.PENDING, ""));
            if (out.size() >= maxCandidates) {
                break;
            }
        }
        return out;
    }

    public static GraphBuilder.Node make(AgentModule.ModuleContext ctx) {
        List<AgentTool> pool = ctx.tools();
        boolean hasSearch = hasTool(pool, "web_search");
        int maxCandidates = ctx.settings().miner.maxCandidates;
        return (state, nodeCtx) -> {
            String goal = MinerState.goal(state);
            if (goal.isEmpty()) {
                goal = MinerState.lastHumanText(state.messages());
            }
            if (goal.isEmpty()) {
                goal = "（未提供目标）";
            }
            List<String> queries = MinerState.seedQueries(state);
            List<String> errors = new ArrayList<>(MinerState.errors(state));
            if (!hasSearch) {
                String note = "共享池中没有 web_search（TOOLKIT_ENABLED 未开启），发现阶段跳过";
                errors.add(note);
                MinerStreaming.emitPlan(nodeCtx,
                        MinerStreaming.displayTasks(List.of(), true, false, false),
                        "progress", note);
                Map<String, Object> update = new LinkedHashMap<>();
                update.put(MinerState.CANDIDATES, List.of());
                update.put(MinerState.ERRORS, errors);
                update.put(MinerState.STAGE, MinerState.STAGE_EXTRACT);
                update.put(MinerState.CONTINUE_RUN, false);
                return update;
            }
            List<String> snippets = new ArrayList<>();
            for (String query : queries) {
                String args = "{\"query\":" + jsonString(query) + ",\"max_results\":6}";
                String result = nodeCtx.callTool("web_search", args);
                if (isToolError(result, "web_search")) {
                    errors.add("搜索失败 '" + query + "': " + result);
                } else {
                    snippets.add(result);
                }
            }
            String aggregated = shrinkSearchSnippets(snippets, DISCOVER_SNIPPET_CHARS);
            List<Map<String, Object>> candidates;
            try {
                String prompt = MinerPrompts.discover(goal, aggregated, maxCandidates);
                JsonNode node = MinerStructured.invoke(ctx, MinerStructured.CANDIDATE_LIST_SCHEMA, prompt);
                candidates = normalizeCandidates(MinerStructured.parseCandidateList(node), maxCandidates);
            } catch (Exception e) {
                errors.add("候选解析失败: " + e.getMessage());
                candidates = new ArrayList<>();
            }
            List<Map<String, Object>> tasks = MinerStreaming.displayTasks(
                    candidates, true, false, false);
            MinerStreaming.emitPlan(nodeCtx, tasks, "progress",
                    "发现 " + candidates.size() + " 个候选实体");
            MinerPersist.persistMining(ctx, nodeCtx, tasks, 0);
            Map<String, Object> update = new LinkedHashMap<>();
            update.put(MinerState.CANDIDATES, candidates);
            update.put(MinerState.ERRORS, errors);
            update.put(MinerState.STAGE, MinerState.STAGE_EXTRACT);
            update.put(MinerState.CONTINUE_RUN, false);
            return update;
        };
    }

    static boolean isToolError(String result, String toolName) {
        if (result == null) {
            return false;
        }
        return result.startsWith("tool execution failed:")
                || result.startsWith("tool '" + toolName + "' exceeded")
                || result.endsWith("。请修正参数后重试");
    }

    static String jsonString(String value) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(value);
        } catch (Exception e) {
            return "\"\"";
        }
    }
}
