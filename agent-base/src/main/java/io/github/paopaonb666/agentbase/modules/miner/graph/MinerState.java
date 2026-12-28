package io.github.paopaonb666.agentbase.modules.miner.graph;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.context.ContextEngine;
import io.github.paopaonb666.agentbase.core.graph.GraphState;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * miner 状态模型与跨图访问助手（ADR-014）——对应 Python 侧
 * {@code modules/miner/state.py}。
 *
 * <p>约定与 planner（决策 6）一致：任何节点与路由函数都不得对非 messages
 * 键做直读，一律走这里的访问助手（{@code getOrDefault} 兜底默认值）。
 * checkpoint 里可能没有 miner 的任何键（图首次落在某线程上 / 或该线程此前
 * 由 chat 图写入）。
 *
 * <p>状态通道（{@link GraphState} extras 的替换通道）：{@code goal}、
 * {@code seed_queries}、{@code candidates}、{@code records}、{@code errors}、
 * {@code finished}、{@code stage}（续跑路由）与 {@code __continue__}（续跑
 * 入口标记）。
 */
public final class MinerState {

    public static final String GOAL = "goal";
    public static final String SEED_QUERIES = "seed_queries";
    public static final String CANDIDATES = "candidates";
    public static final String RECORDS = "records";
    public static final String ERRORS = "errors";
    public static final String FINISHED = "finished";
    public static final String STAGE = "stage";
    public static final String CONTINUE_RUN = "__continue__";

    public static final String STAGE_SCOPE = "scope";
    public static final String STAGE_DISCOVER = "discover";
    public static final String STAGE_EXTRACT = "extract";
    public static final String STAGE_MERGE = "merge";
    public static final String STAGE_REPORT = "report";
    public static final String STAGE_DONE = "done";

    public static final String PENDING = "pending";
    public static final String RUNNING = "running";
    public static final String DONE = "done";
    public static final String FAILED = "failed";

    private MinerState() {}

    public static String goal(GraphState state) {
        Object value = state.get(GOAL);
        return value == null ? "" : String.valueOf(value);
    }

    public static List<String> seedQueries(GraphState state) {
        Object raw = state.get(SEED_QUERIES);
        List<String> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    out.add(String.valueOf(item));
                }
            }
        }
        return out;
    }

    public static List<Map<String, Object>> candidates(GraphState state) {
        return listOfMaps(state.get(CANDIDATES));
    }

    public static List<Map<String, Object>> records(GraphState state) {
        return listOfMaps(state.get(RECORDS));
    }

    public static List<String> errors(GraphState state) {
        Object raw = state.get(ERRORS);
        List<String> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    out.add(String.valueOf(item));
                }
            }
        }
        return out;
    }

    public static boolean finished(GraphState state) {
        Object value = state.get(FINISHED);
        return Boolean.TRUE.equals(value);
    }

    public static String stage(GraphState state) {
        Object value = state.get(STAGE);
        return value == null ? "" : String.valueOf(value);
    }

    public static boolean continueRun(GraphState state) {
        return Boolean.TRUE.equals(state.get(CONTINUE_RUN));
    }

    public static List<Map<String, Object>> listOfMaps(Object raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> e : map.entrySet()) {
                        copy.put(String.valueOf(e.getKey()), e.getValue());
                    }
                    out.add(copy);
                }
            }
        }
        return out;
    }

    public static Map<String, Object> copyMap(Map<String, Object> source) {
        return source == null ? new LinkedHashMap<>() : new LinkedHashMap<>(source);
    }

    public static String str(Map<String, Object> map, String key) {
        if (map == null) {
            return "";
        }
        Object value = map.get(key);
        return value == null ? "" : String.valueOf(value);
    }

    public static int intOf(Map<String, Object> map, String key) {
        if (map == null) {
            return 0;
        }
        Object value = map.get(key);
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text) {
            try {
                return Integer.parseInt(text.strip());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    public static Map<String, Object> newCandidate(int id, String name, String unit,
                                                   String sourceUrl, String status, String note) {
        Map<String, Object> candidate = new LinkedHashMap<>();
        candidate.put("id", id);
        candidate.put("name", name);
        candidate.put("unit", unit);
        candidate.put("source_url", sourceUrl);
        candidate.put("status", status);
        candidate.put("note", note);
        return candidate;
    }

    /** 最后一条 human 消息的文本（兼容多模态 content blocks）；无则空串。 */
    public static String lastHumanText(List<ChatMessage> messages) {
        if (messages == null) {
            return "";
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof UserMessage user) {
                return ContextEngine.contentText(user).strip();
            }
        }
        return "";
    }
}
