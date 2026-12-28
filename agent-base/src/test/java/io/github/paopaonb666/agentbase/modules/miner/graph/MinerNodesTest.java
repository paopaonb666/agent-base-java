package io.github.paopaonb666.agentbase.modules.miner.graph;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * miner 纯函数节点与解析助手（对齐 Python tests/test_miner_nodes.py /
 * test_miner_state.py 的核心断言）。
 */
class MinerNodesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            out.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return out;
    }

    // ── URL 归一与聚合预缩 ─────────────────────────────────────────────

    @Test
    void normalizeUrlMatchesPython() {
        assertEquals("https://a.edu/x", MinerDiscoverNode.normalizeUrl("HTTPS://A.EDU/x/"));
        assertEquals("https://a.edu/Path", MinerDiscoverNode.normalizeUrl("https://a.edu/Path#frag"));
        assertEquals("https://a.edu/list#/2018",
                MinerDiscoverNode.normalizeUrl("https://a.edu/list/#/2018"));
        assertEquals("https://a.edu/x?page=2",
                MinerDiscoverNode.normalizeUrl("https://a.edu/x?page=2"));
        assertEquals("", MinerDiscoverNode.normalizeUrl(""));
    }

    @Test
    void shrinkSearchSnippetsDedupesAndFilters() {
        String raw = """
                以下是从互联网搜索到的相关信息：
                [1] 张三入选名单
                    URL: https://a.edu/x
                    摘要: 张三 2018 年入选 (来源: bing)
                [2] 关于印发管理办法的通知
                    URL: https://b.edu/y
                    摘要: 政策文件
                [3] 重复条目
                    URL: https://a.edu/x/
                    摘要: 重复
                [4] 非 http 条目
                    URL: ftp://c.edu/z
                    摘要: 丢弃
                """;
        String out = MinerDiscoverNode.shrinkSearchSnippets(List.of(raw), 200);
        assertTrue(out.contains("张三入选名单 | https://a.edu/x | 张三 2018 年入选"), out);
        assertFalse(out.contains("管理办法"), out);
        assertFalse(out.contains("重复条目"), out);
        assertFalse(out.contains("ftp://"), out);
        assertFalse(out.contains("(来源: bing)"), out);
    }

    @Test
    void shrinkSearchSnippetsKeepsUnparsedRaw() {
        String out = MinerDiscoverNode.shrinkSearchSnippets(List.of("纯文本结果，无 URL 行"), 10);
        assertEquals("纯文本结果，无 URL 行", out);
    }

    @Test
    void normalizeCandidatesDedupesAndCaps() {
        List<MinerStructured.CandidateDraft> drafts = List.of(
                new MinerStructured.CandidateDraft("张三", "清华大学", "https://a.edu/x"),
                new MinerStructured.CandidateDraft("张三", "清华大学", "https://a.edu/y"),
                new MinerStructured.CandidateDraft("李四", "", "ftp://bad"),
                new MinerStructured.CandidateDraft("关于印发通知", "", "https://b.edu/z"),
                new MinerStructured.CandidateDraft("王五", "北大", "https://c.edu/w"));
        List<Map<String, Object>> out = MinerDiscoverNode.normalizeCandidates(drafts, 2);
        assertEquals(2, out.size());
        assertEquals(1, MinerState.intOf(out.get(0), "id"));
        assertEquals("张三", MinerState.str(out.get(0), "name"));
        assertEquals("pending", MinerState.str(out.get(0), "status"));
        assertEquals("王五", MinerState.str(out.get(1), "name"));
    }

    // ── 抽取防护 ───────────────────────────────────────────────────────

    @Test
    void anchorWindowKeepsShortContentAndAnchorsLongContent() {
        String shortContent = "正文：张三 2018 年入选";
        assertEquals(shortContent, MinerExtractNode.anchorWindow(shortContent, "张三", "清华", 20000));

        String filler = "无关内容".repeat(4000);
        String longContent = filler + "张三 2018 年入选科技创新领军人才" + filler
                + "清华大学 教授" + filler;
        String window = MinerExtractNode.anchorWindow(longContent, "张三", "清华大学", 20000);
        assertTrue(window.contains("张三 2018 年入选"), "锚定窗口应包含命中点周边");
        assertTrue(window.length() <= 8000, "窗口总量受触发长度约束：" + window.length());
        assertTrue(window.contains("……（中略）……"), "多处命中以省略标记衔接");
    }

    @Test
    void anchorWindowMissFallsBackToHead() {
        String content = "甲".repeat(9000);
        String window = MinerExtractNode.anchorWindow(content, "不存在", "", 5000);
        assertEquals(5000, window.length());
        assertEquals(content.substring(0, 5000), window);
    }

    @Test
    void junkContentDetection() {
        assertTrue(MinerExtractNode.isJunkContent("未找到相关搜索结果，请换个关键词"));
        assertTrue(MinerExtractNode.isJunkContent("tool execution failed: timeout"));
        assertFalse(MinerExtractNode.isJunkContent("正文：张三 2018 年入选"));
        assertFalse(MinerExtractNode.isJunkContent(""));
    }

    @Test
    void thinFieldCountCountsSubstantiveFields() {
        assertEquals(0, MinerExtractNode.thinFieldCount(map("name", "张三")));
        assertEquals(1, MinerExtractNode.thinFieldCount(map("name", "张三", "year", "2018")));
        assertEquals(2, MinerExtractNode.thinFieldCount(
                map("name", "张三", "year", "2018", "unit", "清华")));
    }

    // ── 合并去重 ───────────────────────────────────────────────────────

    @Test
    void mergeRecordsNormalizesAndDisclosesConflicts() {
        List<Map<String, Object>> records = new ArrayList<>();
        records.add(map("name", "张三", "unit", "清华大学", "year", "2018",
                "confidence", "高", "source_url", "https://a.edu/x"));
        records.add(map("name", "张 三", "unit", "清华大学", "year", "2019",
                "confidence", "中", "source_url", "https://b.edu/y"));
        MinerMergeNode.MergeResult result = MinerMergeNode.mergeRecords(records);
        assertEquals(1, result.merged().size());
        assertEquals(1, result.conflicts());
        Map<String, Object> merged = result.merged().get(0);
        assertEquals("张三", merged.get("name"));
        assertEquals("中", merged.get("confidence"), "冲突 → 组内最低置信度");
        String notes = MinerState.str(merged, "notes");
        assertTrue(notes.contains("[冲突]"), notes);
        assertTrue(notes.contains("year: 2018 / 2019"), notes);
    }

    @Test
    void mergeRecordsPureDuplicateIsNotConflict() {
        List<Map<String, Object>> records = new ArrayList<>();
        records.add(map("name", "张三", "unit", "清华大学", "year", "2018", "confidence", "高"));
        records.add(map("name", "张三", "unit", "清华大学", "year", "2018", "confidence", "低"));
        MinerMergeNode.MergeResult result = MinerMergeNode.mergeRecords(records);
        assertEquals(1, result.merged().size());
        assertEquals(0, result.conflicts());
        assertEquals("高", result.merged().get(0).get("confidence"));
    }

    @Test
    void mergeRecordsFillsMissingSourceUrl() {
        List<Map<String, Object>> records = new ArrayList<>();
        records.add(map("name", "张三", "unit", "清华大学", "confidence", "高"));
        records.add(map("name", "张三", "unit", "清华大学", "confidence", "高",
                "source_url", "https://b.edu/y"));
        MinerMergeNode.MergeResult result = MinerMergeNode.mergeRecords(records);
        assertEquals("https://b.edu/y", result.merged().get(0).get("source_url"));
    }

    // ── 报告渲染与展示任务表 ───────────────────────────────────────────

    @Test
    void renderMarkdownAndCsvMatchContract() {
        List<Map<String, Object>> records = List.of(
                map("name", "张三", "unit", "清华", "year", "2018", "confidence", "高",
                        "source_url", "https://a.edu/x", "notes", "含|竖线\n换行"));
        String md = MinerReportNode.renderMarkdown(records);
        assertTrue(md.startsWith("| 姓名 | 单位 | 入选年份/批次 |"), md);
        assertTrue(md.contains("含\\|竖线 换行"), md);
        assertTrue(MinerReportNode.renderMarkdown(List.of()).contains("无有效记录"));

        String csv = MinerReportNode.renderCsv(records);
        assertTrue(csv.startsWith("姓名,单位,入选年份/批次,"), csv);
        assertTrue(csv.contains("\"含|竖线\n换行\""), csv);
        assertTrue(csv.endsWith("\r\n"), csv);
    }

    @Test
    void displayTasksShowsStagesAndCandidateRows() {
        List<Map<String, Object>> candidates = List.of(
                MinerState.newCandidate(1, "张三", "清华", "https://a.edu/x", "done", ""));
        List<Map<String, Object>> tasks = MinerStreaming.displayTasks(candidates, true, false, false);
        assertEquals(4, tasks.size());
        assertEquals("done", tasks.get(0).get("status"));
        assertEquals("抽取：张三 @ 清华", tasks.get(1).get("goal"));
        assertEquals("done", tasks.get(1).get("status"));
        assertEquals(1, tasks.get(1).get("candidate_id"));
        assertEquals("pending", tasks.get(2).get("status"));
        assertEquals("pending", tasks.get(3).get("status"));
    }

    // ── 结构化解析 ─────────────────────────────────────────────────────

    @Test
    void structuredParsersValidateShapes() throws Exception {
        assertEquals(List.of("名单", "表格"),
                MinerStructured.parseSeedPlan(MAPPER.readTree("{\"queries\":[\"名单\",\" 表格 \"]}")));
        assertThrows(IllegalStateException.class,
                () -> MinerStructured.parseSeedPlan(MAPPER.readTree("{\"queries\":[]}")));

        List<MinerStructured.CandidateDraft> drafts = MinerStructured.parseCandidateList(
                MAPPER.readTree("{\"candidates\":[{\"name\":\"张三\",\"unit\":\"清华\",\"source_url\":\"https://a.edu/x\"}]}"));
        assertEquals(1, drafts.size());
        assertEquals("张三", drafts.get(0).name());
        assertThrows(IllegalStateException.class,
                () -> MinerStructured.parseCandidateList(MAPPER.readTree("{\"candidates\":[{\"unit\":\"x\"}]}")));

        Map<String, Object> record = MinerStructured.parseRecordDraft(
                MAPPER.readTree("{\"name\":\"张三\",\"year\":\"2018\",\"unit\":null}"));
        assertEquals("张三", record.get("name"));
        assertEquals("2018", record.get("year"));
        assertFalse(record.containsKey("unit"), "缺失字段省略键（exclude_none 语义）");
        assertEquals("低", record.get("confidence"));
        assertThrows(IllegalStateException.class,
                () -> MinerStructured.parseRecordDraft(MAPPER.readTree("{\"name\":\"张三\",\"confidence\":\"很高\"}")));
    }

    @Test
    void structuredInvokeExtractsBalancedJsonFromProse() {
        // 平衡括号提取：前后散文 + 围栏 + 尾注含花括号。
        String raw = "好的，结果如下：\n```json\n{\"queries\":[\"名单\"]}\n```\n备注 {不是 JSON}";
        String block = io.github.paopaonb666.agentbase.core.text.JsonBlocks.firstBalancedObject(raw);
        assertNotNull(block);
        assertEquals("{\"queries\":[\"名单\"]}", block);
    }
}
