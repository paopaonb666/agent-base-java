package io.github.paopaonb666.agentbase.modules.miner.graph;

import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.graph.GraphBuilder;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * merge 节点（ADR-014 阶段 4）：记录去重与冲突标记（纯函数，无 LLM）——
 * 对应 Python 侧 {@code modules/miner/nodes_merge.py}。
 *
 * <p>去重键 = 规范化（姓名, 单位）；同键记录按置信度排序取最优为基底，
 * 其余记录中非空且不同的字段并入备注（冲突披露，不静默取舍）。规范化只去
 * 空白与全角差异，不做同音字合并——宁可多留一行人工复核，不可静默错并
 * 两个人。
 */
public final class MinerMergeNode {

    private static final List<String> COMPARE_FIELDS = List.of(
            "name", "unit", "year", "category", "research_field", "position", "advisor");
    private static final Map<String, Integer> CONFIDENCE_ORDER = Map.of("高", 0, "中", 1, "低", 2);
    private static final Pattern PUNCT = Pattern.compile("[\\s·・．.，,、'-]+");

    private MinerMergeNode() {}

    /** 去重键：全角→半角、去空白与常见间隔符、小写。 */
    public static String normalizeKey(String name, String unit) {
        return norm(name) + "|" + norm(unit);
    }

    private static String norm(String value) {
        String normalized = Normalizer.normalize(value == null ? "" : value, Normalizer.Form.NFKC);
        return PUNCT.matcher(normalized).replaceAll("").toLowerCase(Locale.ROOT);
    }

    public record MergeResult(List<Map<String, Object>> merged, int conflicts) {}

    /** 去重合并：返回 (合并后的记录, 冲突记录数)。 */
    public static MergeResult mergeRecords(List<Map<String, Object>> records) {
        Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();
        for (Map<String, Object> record : records) {
            String key = normalizeKey(MinerState.str(record, "name"), MinerState.str(record, "unit"));
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(record);
        }
        List<Map<String, Object>> merged = new ArrayList<>();
        int conflicts = 0;
        for (List<Map<String, Object>> group : groups.values()) {
            group.sort((a, b) -> Integer.compare(
                    CONFIDENCE_ORDER.getOrDefault(MinerState.str(a, "confidence"), 2),
                    CONFIDENCE_ORDER.getOrDefault(MinerState.str(b, "confidence"), 2)));
            Map<String, Object> base = new LinkedHashMap<>(group.get(0));
            if (group.size() > 1) {
                List<String> notes = new ArrayList<>();
                String baseNotes = MinerState.str(base, "notes").strip();
                if (!baseNotes.isEmpty()) {
                    notes.add(baseNotes);
                }
                boolean hasConflict = false;
                for (int i = 1; i < group.size(); i++) {
                    Map<String, Object> other = group.get(i);
                    List<String> diffs = new ArrayList<>();
                    for (String field : COMPARE_FIELDS) {
                        String otherValue = MinerState.str(other, field);
                        if (!otherValue.strip().isEmpty()
                                && !otherValue.equals(MinerState.str(base, field))) {
                            diffs.add(field + ": " + MinerState.str(base, field) + " / " + otherValue);
                        }
                    }
                    if (!diffs.isEmpty()) {
                        hasConflict = true;
                        notes.add("[冲突] " + String.join("; ", diffs));
                    }
                    if (MinerState.str(base, "source_url").strip().isEmpty()
                            && !MinerState.str(other, "source_url").isEmpty()) {
                        base.put("source_url", other.get("source_url"));
                    }
                }
                base.put("notes", String.join("；", notes));
                if (hasConflict) {
                    conflicts++;
                    String lastConfidence = MinerState.str(group.get(group.size() - 1), "confidence");
                    if (!lastConfidence.isEmpty()) {
                        base.put("confidence", lastConfidence);
                    }
                }
            }
            merged.add(base);
        }
        return new MergeResult(merged, conflicts);
    }

    public static GraphBuilder.Node make(AgentModule.ModuleContext ctx) {
        return (state, nodeCtx) -> {
            List<Map<String, Object>> records = MinerState.records(state);
            List<Map<String, Object>> candidates = MinerState.candidates(state);
            MergeResult result = mergeRecords(records);
            String detail = "合并去重 " + records.size() + " → " + result.merged().size()
                    + "（" + result.conflicts() + " 组冲突）";
            List<Map<String, Object>> tasks = MinerStreaming.displayTasks(
                    candidates, true, true, false);
            MinerStreaming.emitPlan(nodeCtx, tasks, "progress", detail);
            MinerPersist.persistMining(ctx, nodeCtx, tasks, result.merged().size());
            Map<String, Object> update = new LinkedHashMap<>();
            update.put(MinerState.RECORDS, result.merged());
            update.put(MinerState.STAGE, MinerState.STAGE_REPORT);
            update.put(MinerState.CONTINUE_RUN, false);
            return update;
        };
    }
}
