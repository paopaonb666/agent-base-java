package io.github.paopaonb666.agentbase.core.tools;

import dev.langchain4j.agent.tool.ToolSpecification;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** 工具路由：按查询词与工具名/描述词面重叠选 top-K；默认关闭，无匹配时回退全量。 */
public final class ToolRouter {

    private ToolRouter() {}

    public static List<ToolSpecification> route(String query, List<ToolSpecification> all,
                                                int topK, int recentRounds) {
        if (query == null || query.isBlank() || all.size() <= topK) {
            return all;
        }
        Set<String> terms = terms(query);
        List<Scored> scored = new ArrayList<>();
        for (ToolSpecification spec : all) {
            String text = (spec.name() == null ? "" : spec.name()) + " "
                    + (spec.description() == null ? "" : spec.description());
            long score = terms.stream().filter(terms(text)::contains).count();
            scored.add(new Scored(spec, score));
        }
        scored.sort(Comparator.comparingLong(Scored::score).reversed());
        List<ToolSpecification> out = new ArrayList<>();
        for (Scored s : scored) {
            if (out.size() >= Math.max(1, topK)) break;
            out.add(s.spec());
        }
        return out;
    }

    private record Scored(ToolSpecification spec, long score) {}

    private static Set<String> terms(String text) {
        Set<String> out = new LinkedHashSet<>();
        for (String t : text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}_-]+")) {
            if (t.length() >= 2) out.add(t);
        }
        return out;
    }
}
