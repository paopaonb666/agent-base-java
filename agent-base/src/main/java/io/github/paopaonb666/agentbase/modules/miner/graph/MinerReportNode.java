package io.github.paopaonb666.agentbase.modules.miner.graph;

import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.core.util.Separators;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.graph.GraphBuilder;
import io.github.paopaonb666.agentbase.extensions.events.Events;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * report 节点（ADR-014 阶段 5）：结构化记录 → 产物文件 + 最终答复——对应
 * Python 侧 {@code modules/miner/nodes_report.py}。
 *
 * <p>确定性渲染（无 LLM）：Markdown 表格 + CSV（utf-8-sig，Excel 直开）+
 * JSON，写入 {@code miner.artifactDir}。最终 AI 消息只含产物路径、数量摘要
 * 与冲突提示——正文从不进对话上下文。
 */
public final class MinerReportNode {

    private static final List<String[]> HEADERS = List.of(
            new String[]{"name", "姓名"},
            new String[]{"unit", "单位"},
            new String[]{"year", "入选年份/批次"},
            new String[]{"category", "入选类别"},
            new String[]{"research_field", "研究领域"},
            new String[]{"position", "职务"},
            new String[]{"advisor", "导师"},
            new String[]{"confidence", "置信度"},
            new String[]{"source_url", "来源"},
            new String[]{"notes", "备注"});

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private MinerReportNode() {}

    /** 记录 → Markdown 表格（对话与 .md 产物同款渲染）。 */
    public static String renderMarkdown(List<Map<String, Object>> records) {
        if (records.isEmpty()) {
            return "| 姓名 | 备注 |\n| --- | --- |\n| — | 无有效记录 |\n";
        }
        StringBuilder out = new StringBuilder();
        out.append("| ");
        for (int i = 0; i < HEADERS.size(); i++) {
            if (i > 0) {
                out.append(" | ");
            }
            out.append(HEADERS.get(i)[1]);
        }
        out.append(" |\n| ");
        for (int i = 0; i < HEADERS.size(); i++) {
            if (i > 0) {
                out.append(" | ");
            }
            out.append("---");
        }
        out.append(" |\n");
        for (Map<String, Object> record : records) {
            out.append("| ");
            for (int i = 0; i < HEADERS.size(); i++) {
                if (i > 0) {
                    out.append(" | ");
                }
                String cell = MinerState.str(record, HEADERS.get(i)[0])
                        .replace("|", "\\|").replace("\n", " ");
                out.append(cell);
            }
            out.append(" |\n");
        }
        return out.toString();
    }

    /** 记录 → CSV 文本（utf-8-sig 由写盘层负责，此处纯文本）。 */
    public static String renderCsv(List<Map<String, Object>> records) {
        StringBuilder out = new StringBuilder();
        List<String> header = new ArrayList<>();
        for (String[] pair : HEADERS) {
            header.add(pair[1]);
        }
        out.append(csvRow(header));
        for (Map<String, Object> record : records) {
            List<String> row = new ArrayList<>();
            for (String[] pair : HEADERS) {
                row.add(MinerState.str(record, pair[0]));
            }
            out.append(csvRow(row));
        }
        return out.toString();
    }

    private static String csvRow(List<String> cells) {
        StringBuilder row = new StringBuilder();
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) {
                row.append(',');
            }
            row.append(csvField(cells.get(i)));
        }
        row.append("\r\n");
        return row.toString();
    }

    private static String csvField(String value) {
        String text = value == null ? "" : value;
        if (text.contains(",") || text.contains("\"") || text.contains("\n")
                || text.contains("\r")) {
            return "\"" + text.replace("\"", "\"\"") + "\"";
        }
        return text;
    }

    private static String threadRaw(String threadId) {
        if (threadId != null && threadId.contains(":")) {
            return threadId.substring(threadId.lastIndexOf(':') + 1);
        }
        return threadId == null || threadId.isEmpty() ? "run" : threadId;
    }

    private static String renderJson(List<Map<String, Object>> records) {
        try {
            Separators separators = Separators.createDefaultInstance()
                    .withObjectFieldValueSpacing(Separators.Spacing.AFTER);
            DefaultPrettyPrinter printer = new DefaultPrettyPrinter(separators);
            DefaultIndenter indenter = new DefaultIndenter("  ", "\n");
            printer.indentObjectsWith(indenter);
            printer.indentArraysWith(indenter);
            return MAPPER.writer(printer).writeValueAsString(records);
        } catch (Exception e) {
            throw new IllegalStateException("miner: JSON 产物序列化失败", e);
        }
    }

    public static GraphBuilder.Node make(AgentModule.ModuleContext ctx) {
        Path artifactDir = Path.of(ctx.settings().miner.artifactDir);
        return (state, nodeCtx) -> {
            List<Map<String, Object>> records = MinerState.records(state);
            List<Map<String, Object>> candidates = MinerState.candidates(state);
            List<String> errors = MinerState.errors(state);
            String threadId = nodeCtx.config().threadId();
            if (records.isEmpty()) {
                List<Map<String, Object>> tasks = MinerStreaming.displayTasks(
                        candidates, true, true, true);
                String detail = "未获得有效记录"
                        + (errors.isEmpty() ? "" : "（" + errors.size() + " 条过程告警）");
                MinerStreaming.emitPlan(nodeCtx, tasks, "done", detail);
                MinerPersist.persistMining(ctx, nodeCtx, tasks, 0);
                List<String> lines = new ArrayList<>();
                lines.add("挖掘失败：没有产出任何结构化记录（" + candidates.size()
                        + " 个候选，" + errors.size() + " 条过程告警）。");
                if (!errors.isEmpty()) {
                    lines.add("首要原因：" + trunc(errors.get(0), 200));
                }
                lines.add("可调整挖掘目标（或检查网络/工具配置）后重试。");
                Map<String, Object> update = new LinkedHashMap<>();
                update.put("messages", List.of(AiMessage.from(String.join("\n", lines))));
                update.put(MinerState.STAGE, MinerState.STAGE_DONE);
                update.put(MinerState.CONTINUE_RUN, false);
                return update;
            }
            String stem = threadRaw(threadId);
            Path outDir = artifactDir.resolve(stem);
            Path csvPath = outDir.resolve(stem + ".csv");
            Path jsonPath = outDir.resolve(stem + ".json");
            Path mdPath = outDir.resolve(stem + ".md");
            try {
                Files.createDirectories(outDir);
                String bom = String.valueOf((char) 0xFEFF);
                Files.writeString(csvPath, bom + renderCsv(records), StandardCharsets.UTF_8);
                Files.writeString(jsonPath, renderJson(records), StandardCharsets.UTF_8);
                Files.writeString(mdPath, renderMarkdown(records), StandardCharsets.UTF_8);
            } catch (Exception e) {
                throw new IllegalStateException("miner: 产物写入失败: " + e.getMessage(), e);
            }

            int failed = 0;
            for (Map<String, Object> candidate : candidates) {
                if (MinerState.FAILED.equals(MinerState.str(candidate, "status"))) {
                    failed++;
                }
            }
            int conflictRows = 0;
            for (Map<String, Object> record : records) {
                if (MinerState.str(record, "notes").contains("[冲突]")) {
                    conflictRows++;
                }
            }
            List<Events.Source> sources = new ArrayList<>();
            Set<String> seenUrls = new HashSet<>();
            for (Map<String, Object> record : records) {
                String url = MinerState.str(record, "source_url");
                if (!url.isEmpty() && seenUrls.add(url)) {
                    sources.add(new Events.Source(MinerState.str(record, "name"), url));
                }
            }
            MinerStreaming.emitSources(nodeCtx,
                    sources.subList(0, Math.min(sources.size(), 10)));

            List<String> lines = new ArrayList<>();
            lines.add("挖掘完成：" + records.size() + " 条结构化记录"
                    + (failed > 0 ? "（" + failed + " 个候选抽取失败）" : "")
                    + (conflictRows > 0 ? "，" + conflictRows + " 条含来源冲突（见备注列）" : ""));
            lines.add("- CSV：" + csvPath);
            lines.add("- JSON：" + jsonPath);
            lines.add("- Markdown：" + mdPath);
            if (!errors.isEmpty()) {
                lines.add("过程告警 " + errors.size() + " 条（首条）：" + trunc(errors.get(0), 200));
            }
            List<Map<String, Object>> tasks = MinerStreaming.displayTasks(
                    candidates, true, true, true);
            MinerStreaming.emitPlan(nodeCtx, tasks, "done", "产物已写入 " + outDir);
            MinerPersist.persistMining(ctx, nodeCtx, tasks, records.size());
            Map<String, Object> update = new LinkedHashMap<>();
            update.put("messages", List.of(AiMessage.from(String.join("\n", lines))));
            update.put(MinerState.FINISHED, true);
            update.put(MinerState.STAGE, MinerState.STAGE_DONE);
            update.put(MinerState.CONTINUE_RUN, false);
            return update;
        };
    }

    private static String trunc(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max);
    }
}
