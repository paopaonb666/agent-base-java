package io.github.paopaonb666.agentbase.toolkit.search;


import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import io.github.paopaonb666.agentbase.core.text.CharMetrics;


/**
 * 搜索结果管线：缓存（见 {@link SearchCache}）→ 质量过滤 → 相关性评分
 * → 渲染（对应 Python 侧 {@code search/pipeline.py}）。
 *
 * <p>低质结果模式（URL/标题黑名单）：基座默认保守集（引擎无关的流水线
 * 产物垃圾源，宁缺毋滥——审查 A-32 裁决：模式有争议就只留最高置信集）；
 * chat-agent 的"字典站/拼音站"业务名单仍不入基座。部署方经
 * {@code SEARCH_LOW_QUALITY_URL_PATTERNS} / {@code SEARCH_LOW_QUALITY_TITLE_PATTERNS}
 * 整体覆写（逗号分隔；配置含空串=显式清空，未配置=基座默认）。
 */
public final class SearchPipeline {

    /**
     * 基座默认低质 URL 模式（子串匹配，小写比较）：只收两类无争议形态——
     * Google 缓存页（服务已停，结果恒死链）与 translate.goog 翻译代理页
     * （机器翻译镜像，agent 应引用原始来源）。
     */
    public static final List<String> BASE_LOW_QUALITY_URL_PATTERNS = List.of(
            "webcache.googleusercontent.com",
            "translate.goog");
    /**
     * 基座默认低质标题模式：刻意空——标题匹配是内容判断，不存在引擎无关
     * 的高置信集（业务名单属部署方）。
     */
    public static final List<String> BASE_LOW_QUALITY_TITLE_PATTERNS = List.of();

    private SearchPipeline() {
    }

    /**
     * Settings 串（逗号分隔模式）→ 模式表：{@code null}=未配置，回落
     * 基座默认；非 null（含空串）=整体替换（空串=显式清空）。
     */
    public static List<String> parsePatterns(String configured, List<String> baseDefaults) {
        if (configured == null) {
            return baseDefaults;
        }
        List<String> parsed = new ArrayList<>();
        for (String part : configured.split(",")) {
            String p = part.trim().toLowerCase();
            if (!p.isEmpty()) {
                parsed.add(p);
            }
        }
        return List.copyOf(parsed);
    }

    /** 按 URL/标题模式过滤低质结果；模式由调用方传入（Settings 装配）。 */
    public static boolean isLowQuality(SearchResult result,
                                       List<String> urlPatterns,
                                       List<String> titlePatterns) {
        String url = result.url().toLowerCase();
        String title = result.title().toLowerCase();
        for (String p : urlPatterns) {
            if (url.contains(p.toLowerCase())) {
                return true;
            }
        }
        for (String p : titlePatterns) {
            if (title.contains(p.toLowerCase())) {
                return true;
            }
        }
        return false;
    }

    /** 便捷形态：基座默认模式（未配置 Settings 的部署同口径）。 */
    public static boolean isLowQuality(SearchResult result) {
        return isLowQuality(result, BASE_LOW_QUALITY_URL_PATTERNS, BASE_LOW_QUALITY_TITLE_PATTERNS);
    }

    /** query 词项在 title/snippet 中的匹配度；标题匹配权重更高。 */
    public static double scoreRelevance(SearchResult result, String query) {
        // #244：分词改用基座公共件（ASCII 词 + CJK 二元组）——中文查询此前
        // 被空白切分切成不出词项，排序退化为引擎原始序。
        List<String> allTerms = io.github.paopaonb666.agentbase.core.text.QueryTerms.tokenize(
                query.toLowerCase());
        List<String> terms = new ArrayList<>();
        for (String t : allTerms) {
            if (t.length() > 1) {
                terms.add(t);
            }
        }
        if (terms.isEmpty()) {
            // P10：单字中文查询 bigram 切空——回退单字词项，避免相关性恒 0。
            terms.addAll(allTerms);
        }
        if (terms.isEmpty()) {
            return 0.0;
        }
        String title = result.title().toLowerCase();
        String snippet = result.snippet().toLowerCase();
        int matches = 0;
        int titleMatches = 0;
        for (String t : terms) {
            if (title.contains(t) || snippet.contains(t)) {
                matches++;
            }
            if (title.contains(t)) {
                titleMatches++;
            }
        }
        return matches + titleMatches * 2.0;
    }

    private record Scored(double score, SearchResult result) {
    }

    /** 过滤低质结果、按相关性降序排序并重新编号（排序稳定，平局保持原序）。 */
    public static List<SearchResult> filterAndRank(List<SearchResult> results, String query,
                                                   int maxResults) {
        return filterAndRank(results, query, maxResults,
                BASE_LOW_QUALITY_URL_PATTERNS, BASE_LOW_QUALITY_TITLE_PATTERNS);
    }

    /** 同上，模式由调用方传入（Settings 装配的部署覆写口径）。 */
    public static List<SearchResult> filterAndRank(List<SearchResult> results, String query,
                                                   int maxResults,
                                                   List<String> urlPatterns,
                                                   List<String> titlePatterns) {
        List<Scored> scored = new ArrayList<>();
        for (SearchResult r : results) {
            if (!isLowQuality(r, urlPatterns, titlePatterns)) {
                scored.add(new Scored(scoreRelevance(r, query), r));
            }
        }
        scored.sort(Comparator.comparingDouble(Scored::score).reversed());
        List<SearchResult> ranked = new ArrayList<>();
        for (int i = 0; i < Math.min(maxResults, scored.size()); i++) {
            ranked.add(scored.get(i).result());
        }
        List<SearchResult> out = new ArrayList<>(ranked.size());
        for (int i = 0; i < ranked.size(); i++) {
            SearchResult r = ranked.get(i);
            out.add(new SearchResult(r.title(), r.url(), r.snippet(), i + 1, r.engine()));
        }
        return out;
    }

    /**
     * A-31 搜索结果语义 rerank（{@code SEARCH_RERANK_ENABLED} 默认关）：
     * 相关性打分之后的 embedding 余弦重排——短名单（前 {@code pool} 条）
     * 内把「查询↔候选(标题+摘要)」的语义相似度作为唯一排序键重新仲裁
     * （词面/引擎序让位语义序），池外候选按原序接尾并顺延编号。
     *
     * <p>降级语义：embedder 为 null（记忆插件/embedding 未配置）、批量嵌入
     * 返回 null（端点失败/冷却/维度失配——MemoryService.embedBatch 的整体
     * 降级口径）或向量数与文本数不对齐时，<b>原序原样返回</b>（不做部分
     * 重排——部分重排会引入序不一致）；候选数 &lt; 2 无可重排。平局保持
     * 原序（与 filterAndRank 的稳定排序一致）。
     *
     * <p>量化随 #96 场景 eval（RAG 线）——默认关时的行为逐字节不变。
     */
    public static List<SearchResult> rerankByEmbedding(List<SearchResult> ranked, String query,
                                                       java.util.function.Function<List<String>, List<List<Float>>> embedBatch,
                                                       int pool) {
        if (embedBatch == null || ranked == null || ranked.size() < 2 || pool < 2) {
            return ranked;
        }
        int shortlistSize = Math.min(pool, ranked.size());
        List<String> texts = new ArrayList<>(shortlistSize + 1);
        texts.add(query);
        for (int i = 0; i < shortlistSize; i++) {
            texts.add(ranked.get(i).title() + "\n" + ranked.get(i).snippet());
        }
        List<List<Float>> vectors;
        try {
            vectors = embedBatch.apply(texts);
        } catch (Exception e) {
            return ranked;
        }
        if (vectors == null || vectors.size() != texts.size()) {
            return ranked;
        }
        List<Float> queryVector = vectors.get(0);
        if (queryVector == null || queryVector.isEmpty()) {
            return ranked;
        }
        record Scored(SearchResult result, double similarity, int index) {
        }
        List<Scored> scored = new ArrayList<>(shortlistSize);
        for (int i = 0; i < shortlistSize; i++) {
            List<Float> vector = vectors.get(i + 1);
            if (vector == null || vector.isEmpty()) {
                return ranked;
            }
            Double similarity = cosineSimilarity(queryVector, vector);
            if (similarity == null) {
                return ranked;
            }
            scored.add(new Scored(ranked.get(i), similarity, i));
        }
        scored.sort((a, b) -> {
            int bySim = Double.compare(b.similarity(), a.similarity());
            return bySim != 0 ? bySim : Integer.compare(a.index(), b.index());
        });
        List<SearchResult> out = new ArrayList<>(ranked.size());
        for (int i = 0; i < scored.size(); i++) {
            SearchResult r = scored.get(i).result();
            out.add(new SearchResult(r.title(), r.url(), r.snippet(), i + 1, r.engine()));
        }
        for (int i = shortlistSize; i < ranked.size(); i++) {
            SearchResult r = ranked.get(i);
            out.add(new SearchResult(r.title(), r.url(), r.snippet(), i + 1, r.engine()));
        }
        return out;
    }

    /**
     * 余弦相似度；任一向量零范数或维度不齐返回 null（调用方降级）。
     * 与记忆侧 Retrieval.cosineSimilarity 同公式（core 不依赖 memory 包，
     * 此处独立实现——float 求和口径一致性对该用途无影响）。
     */
    static Double cosineSimilarity(List<Float> a, List<Float> b) {
        if (a.size() != b.size() || a.isEmpty()) {
            return null;
        }
        // 数值稳定（1052c65）：按各自 max|xi| 重缩放，避免下溢/溢出。
        double scaleA = 0.0;
        double scaleB = 0.0;
        for (int i = 0; i < a.size(); i++) {
            scaleA = Math.max(scaleA, Math.abs(a.get(i)));
            scaleB = Math.max(scaleB, Math.abs(b.get(i)));
        }
        if (scaleA == 0.0 || scaleB == 0.0) {
            return null;
        }
        double dot = 0.0;
        double normA = 0.0;
        double normB = 0.0;
        for (int i = 0; i < a.size(); i++) {
            double x = a.get(i) / scaleA;
            double y = b.get(i) / scaleB;
            dot += x * y;
            normA += x * x;
            normB += y * y;
        }
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }

    /** 目录 #30：per-snippet 截断 + 总预算（工具重会话的最大单项）。 */
    static final int SNIPPET_MAX_CHARS = 240;
    static final int WEB_CONTEXT_MAX_CHARS = 4000;

    /**
     * 把结果渲染为带编号的引用上下文（编号供模型在回复中标注来源）。
     *
     * <p>截断与预算（目录 #30）：单条摘要截 240 字符、整体 4000 字符兜底。
     * engine 标签去除（目录 #34）：对模型无用，每条省 ~30 字符的逐轮重发；
     * URL 保留（discover 需要链接）。尾行引用约定为 Java 侧扩展
     * （#254/#338），Python 侧差异登记在案。
     */
    public static String formatWebContext(List<SearchResult> results) {
        if (results.isEmpty()) {
            return "";
        }
        String header = "以下是从互联网搜索到的相关信息：\n";
        String footer = "\n（回答引用以上来源时，请用 [n] 标注对应序号）";
        // P13：条目粒度截断——末尾 [:4000] 兜底会在条目中间静默截断；
        // 超预算的条目整条省略并标注剩余条数，总预算含尾行引用。
        List<String> blocks = new ArrayList<>();
        int omitted = 0;
        for (int i = 0; i < results.size(); i++) {
            SearchResult r = results.get(i);
            String block = "[" + r.position() + "] " + r.title() + "\n"
                    + "    URL: " + r.url() + "\n"
                    + "    摘要: " + CharMetrics.head(r.snippet(), SNIPPET_MAX_CHARS) + "\n";
            List<String> trial = new ArrayList<>(blocks);
            trial.add(block);
            if (CharMetrics.len(renderWebContext(header, footer, trial, 0)) > WEB_CONTEXT_MAX_CHARS) {
                omitted = results.size() - i;
                break;
            }
            blocks.add(block);
        }
        String rendered = renderWebContext(header, footer, blocks, omitted);
        while (CharMetrics.len(rendered) > WEB_CONTEXT_MAX_CHARS && !blocks.isEmpty()) {
            blocks.remove(blocks.size() - 1);
            omitted++;
            rendered = renderWebContext(header, footer, blocks, omitted);
        }
        return rendered;
    }

    private static String renderWebContext(String header, String footer,
                                           List<String> blocks, int omitted) {
        StringBuilder sb = new StringBuilder(header);
        if (!blocks.isEmpty()) {
            sb.append('\n');
            for (int i = 0; i < blocks.size(); i++) {
                if (i > 0) {
                    sb.append('\n');
                }
                sb.append(blocks.get(i));
            }
        }
        if (omitted > 0) {
            if (!blocks.isEmpty()) {
                sb.append('\n');
            }
            sb.append("…（后续 ").append(omitted).append(" 条已省略）");
        }
        sb.append(footer);
        return sb.toString();
    }
}
