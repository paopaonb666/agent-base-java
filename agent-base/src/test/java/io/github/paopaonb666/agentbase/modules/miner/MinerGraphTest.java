package io.github.paopaonb666.agentbase.modules.miner;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.InMemoryCheckpointer;
import io.github.paopaonb666.agentbase.core.graph.RunConfig;
import io.github.paopaonb666.agentbase.core.llm.ModelRuntime;
import io.github.paopaonb666.agentbase.core.tools.AgentTool;
import io.github.paopaonb666.agentbase.core.tools.ToolPool;
import io.github.paopaonb666.agentbase.extensions.events.Events;
import io.github.paopaonb666.agentbase.modules.miner.graph.MinerGraphs;
import io.github.paopaonb666.agentbase.modules.miner.graph.MinerState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * miner 图端到端测试（对齐 Python tests/test_miner_graph.py /
 * test_miner_continue_endpoint.py 的核心场景）：五阶段全通、冲突合并、
 * 完成态 continue 空转、extract 中断态续跑、旁路收割、薄记录补源、
 * 抓取降级与同 URL 共享。
 */
class MinerGraphTest {

    private static final class ScriptedModel implements ModelRuntime {
        private final Deque<AiMessage> script = new ArrayDeque<>();
        final List<List<ChatMessage>> received =
                java.util.Collections.synchronizedList(new ArrayList<>());

        ScriptedModel(String... responses) {
            for (String response : responses) {
                script.add(AiMessage.from(response));
            }
        }

        private synchronized AiMessage next() {
            AiMessage next = script.poll();
            if (next == null) {
                throw new IllegalStateException("scripted responses exhausted");
            }
            return next;
        }

        @Override
        public ChatModel chat() {
            return new ChatModel() {
                @Override
                public ChatResponse doChat(ChatRequest request) {
                    received.add(List.copyOf(request.messages()));
                    return ChatResponse.builder().aiMessage(next()).build();
                }
            };
        }

        @Override
        public StreamingChatModel streaming() {
            return null;
        }

        @Override
        public AiMessage stream(List<ChatMessage> messages, List<ToolSpecification> tools,
                                Consumer<String> onDelta) {
            received.add(List.copyOf(messages));
            return next();
        }

        @Override
        public AiMessage invoke(List<ChatMessage> messages) {
            received.add(List.copyOf(messages));
            return next();
        }
    }

    private static final class RecordingPlanStore implements AgentModule.PlanStorePort {
        final Map<String, Map<String, Object>> plans = new LinkedHashMap<>();

        @Override
        public void savePlan(String threadId, String module, List<Map<String, Object>> tasks,
                             int cursor, int replans) {
            Map<String, Object> snapshot = new LinkedHashMap<>();
            snapshot.put("thread_id", threadId);
            snapshot.put("module", module);
            snapshot.put("tasks", tasks);
            snapshot.put("cursor", cursor);
            snapshot.put("replans", replans);
            plans.put(threadId, snapshot);
        }

        @Override
        public Map<String, Object> getPlan(String threadId) {
            return plans.get(threadId);
        }

        @Override
        public void deletePlan(String threadId) {
            plans.remove(threadId);
        }
    }

    private static AgentTool tool(String name, java.util.function.Function<String, String> body) {
        return new AgentTool() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description() {
                return "miner 测试桩工具：" + name;
            }

            @Override
            public ToolSpecification specification() {
                return ToolSpecification.builder().name(name).description(description())
                        .parameters(JsonObjectSchema.builder().build()).build();
            }

            @Override
            public String call(String argsJson, ToolContext ctx) {
                return body.apply(argsJson);
            }
        };
    }

    private static AgentTool searchTool() {
        return tool("web_search",
                args -> "[1] 张三入选\n    URL: https://a.edu/x\n    摘要: 结果");
    }

    private static AgentTool fetchTool(String content) {
        return tool("web_fetch", args -> content);
    }

    private static AgentModule.ModuleContext context(Settings settings, ModelRuntime llm,
                                                     InMemoryCheckpointer checkpointer,
                                                     List<AgentTool> tools,
                                                     AgentModule.PlanStorePort planStore) {
        ToolPool pool = ToolPool.build(List.of(), tools, 30.0, Map.of(), null);
        return new AgentModule.ModuleContext(settings, llm, checkpointer, tools, null, planStore,
                pool);
    }

    private static Settings settings(Path artifacts) {
        return Settings.load(Map.of(
                "ENV", "development",
                "MINER_ARTIFACT_DIR", artifacts.toString()), null);
    }

    private static String seedPlan() {
        return "{\"queries\":[\"万人计划 名单\"]}";
    }

    private static String candidateList(String... candidates) {
        return "{\"candidates\":[" + String.join(",", candidates) + "]}";
    }

    private static String candidate(String name, String unit, String url) {
        return "{\"name\":\"" + name + "\",\"unit\":\"" + unit + "\",\"source_url\":\"" + url + "\"}";
    }

    private static String record(String name, String unit, String year, String confidence) {
        return "{\"name\":\"" + name + "\",\"unit\":\"" + unit + "\",\"year\":\"" + year
                + "\",\"confidence\":\"" + confidence + "\"}";
    }

    private static GraphState run(CompiledGraph graph, String threadId, List<ChatMessage> messages,
                                  Map<String, Object> extra, List<Object> events) {
        return graph.stream(new GraphState(messages, extra),
                new RunConfig(threadId, "u1", 25), events::add);
    }

    @Test
    void fullPipelineWritesArtifacts(@TempDir Path tmp) throws Exception {
        ScriptedModel model = new ScriptedModel(
                seedPlan(),
                candidateList(candidate("张三", "清华大学", "https://a.edu/x")),
                record("张三", "清华大学", "2018", "高"));
        InMemoryCheckpointer cp = new InMemoryCheckpointer();
        RecordingPlanStore planStore = new RecordingPlanStore();
        CompiledGraph graph = MinerGraphs.buildMinerGraph(context(settings(tmp.resolve("artifacts")),
                model, cp, List.of(searchTool(), fetchTool("正文：张三 2018 年入选")), planStore));
        List<Object> events = new ArrayList<>();
        GraphState result = run(graph, "miner:g1", List.of(UserMessage.from("挖掘领军人才名单")),
                Map.of(), events);

        assertTrue(MinerState.finished(result));
        assertEquals(1, MinerState.records(result).size());
        assertEquals("张三", MinerState.str(MinerState.records(result).get(0), "name"));
        String finalText = io.github.paopaonb666.agentbase.core.context.ContextEngine
                .contentText((AiMessage) result.messages().get(result.messages().size() - 1));
        assertTrue(finalText.contains("挖掘完成"), finalText);

        Path outDir = tmp.resolve("artifacts").resolve("g1");
        assertTrue(Files.exists(outDir.resolve("g1.csv")));
        assertTrue(Files.exists(outDir.resolve("g1.json")));
        assertTrue(Files.exists(outDir.resolve("g1.md")));
        String csv = Files.readString(outDir.resolve("g1.csv"), StandardCharsets.UTF_8);
        assertTrue(csv.startsWith("\uFEFF"), "CSV 应带 utf-8-sig BOM");
        assertTrue(csv.contains("张三"));
        String json = Files.readString(outDir.resolve("g1.json"), StandardCharsets.UTF_8);
        assertTrue(json.contains("\"name\": \"张三\""), json);
        assertTrue(Files.readString(outDir.resolve("g1.md"), StandardCharsets.UTF_8)
                .contains("| 姓名 |"));

        List<Events.PlanEvent> plans = events.stream()
                .filter(Events.PlanEvent.class::isInstance)
                .map(Events.PlanEvent.class::cast)
                .toList();
        assertTrue(plans.stream().anyMatch(p -> "created".equals(p.status())));
        assertTrue(plans.stream().anyMatch(p -> "done".equals(p.status())));
        assertTrue(events.stream().anyMatch(Events.SourcesEvent.class::isInstance));
        assertNotNull(planStore.getPlan("miner:g1"));
        assertEquals(1, planStore.getPlan("miner:g1").get("cursor"));
    }

    @Test
    void mergeMarksConflictsInPipeline(@TempDir Path tmp) {
        ScriptedModel model = new ScriptedModel(
                seedPlan(),
                candidateList(
                        candidate("张三", "清华大学", "https://a.edu/x"),
                        candidate("张 三", "清华大学", "https://dup.edu/d")),
                record("张三", "清华大学", "2018", "高"),
                record("张 三", "清华大学", "2019", "中"));
        CompiledGraph graph = MinerGraphs.buildMinerGraph(context(settings(tmp.resolve("artifacts")),
                model, new InMemoryCheckpointer(),
                List.of(searchTool(), fetchTool("正文：张三 2018 年入选")), null));
        GraphState result = run(graph, "miner:g2", List.of(UserMessage.from("挖掘")), Map.of(),
                new ArrayList<>());
        List<Map<String, Object>> records = MinerState.records(result);
        assertEquals(1, records.size());
        assertTrue(MinerState.str(records.get(0), "notes").contains("[冲突]"));
        assertEquals("中", MinerState.str(records.get(0), "confidence"));
    }

    @Test
    void continueOnFinishedRunIsNoop(@TempDir Path tmp) {
        ScriptedModel model = new ScriptedModel(
                seedPlan(),
                candidateList(candidate("张三", "清华大学", "https://a.edu/x")),
                record("张三", "清华大学", "2018", "高"));
        InMemoryCheckpointer cp = new InMemoryCheckpointer();
        CompiledGraph graph = MinerGraphs.buildMinerGraph(context(settings(tmp.resolve("artifacts")),
                model, cp, List.of(searchTool(), fetchTool("正文：张三 2018 年入选")), null));
        run(graph, "miner:r1", List.of(UserMessage.from("挖掘")), Map.of(), new ArrayList<>());
        int callsAfterRun = model.received.size();
        assertEquals(3, callsAfterRun);

        GraphState continued = run(graph, "miner:r1", List.of(),
                Map.of(MinerState.CONTINUE_RUN, true), new ArrayList<>());
        assertEquals(callsAfterRun, model.received.size(), "完成态 continue 不得新增模型调用");
        assertTrue(MinerState.finished(continued));
    }

    @Test
    void resumeFromMidPipelineState(@TempDir Path tmp) {
        ScriptedModel model = new ScriptedModel(record("李四", "北京大学", "2019", "高"));
        InMemoryCheckpointer cp = new InMemoryCheckpointer();
        CompiledGraph graph = MinerGraphs.buildMinerGraph(context(settings(tmp.resolve("artifacts")),
                model, cp, List.of(searchTool(), fetchTool("正文：李四 2019 年入选")), null));
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(MinerState.GOAL, "挖掘");
        extra.put(MinerState.SEED_QUERIES, List.of("q"));
        extra.put(MinerState.CANDIDATES, List.of(
                MinerState.newCandidate(1, "张三", "清华大学", "https://a.edu/x", "done", ""),
                MinerState.newCandidate(2, "李四", "北京大学", "https://b.edu/y", "pending", "")));
        extra.put(MinerState.RECORDS, List.of(Map.of(
                "name", "张三", "source_url", "https://a.edu/x", "confidence", "高")));
        extra.put(MinerState.ERRORS, List.of());
        extra.put(MinerState.STAGE, MinerState.STAGE_EXTRACT);
        cp.put("miner:r2", new GraphState(List.of(UserMessage.from("挖掘")), extra));

        GraphState result = run(graph, "miner:r2", List.of(),
                Map.of(MinerState.CONTINUE_RUN, true), new ArrayList<>());
        assertTrue(MinerState.finished(result));
        Set<String> names = MinerState.records(result).stream()
                .map(r -> MinerState.str(r, "name")).collect(Collectors.toSet());
        assertEquals(Set.of("张三", "李四"), names);
        assertEquals(1, model.received.size(), "只消耗李四的抽取调用");
    }

    @Test
    void extractHarvestsCompletedCandidateFromPlanStore(@TempDir Path tmp) {
        ScriptedModel model = new ScriptedModel(record("李四", "北京大学", "2019", "高"));
        InMemoryCheckpointer cp = new InMemoryCheckpointer();
        RecordingPlanStore planStore = new RecordingPlanStore();
        Map<String, Object> savedRecord = new LinkedHashMap<>();
        savedRecord.put("name", "张三");
        savedRecord.put("unit", "清华大学");
        savedRecord.put("year", "2018");
        savedRecord.put("confidence", "高");
        savedRecord.put("source_url", "https://a.edu/x");
        savedRecord.put("candidate_id", 1);
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", 2);
        row.put("goal", "抽取：张三 @ 清华大学");
        row.put("status", "done");
        row.put("candidate_id", 1);
        row.put("record", savedRecord);
        rows.add(row);
        planStore.savePlan("miner:r3", "miner", rows, 1, 0);

        CompiledGraph graph = MinerGraphs.buildMinerGraph(context(settings(tmp.resolve("artifacts")),
                model, cp, List.of(searchTool(), fetchTool("正文：李四 2019 年入选")), planStore));
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(MinerState.GOAL, "挖掘");
        extra.put(MinerState.SEED_QUERIES, List.of("q"));
        extra.put(MinerState.CANDIDATES, List.of(
                MinerState.newCandidate(1, "张三", "清华大学", "https://a.edu/x", "pending", ""),
                MinerState.newCandidate(2, "李四", "北京大学", "https://b.edu/y", "pending", "")));
        extra.put(MinerState.RECORDS, List.of());
        extra.put(MinerState.ERRORS, List.of());
        extra.put(MinerState.STAGE, MinerState.STAGE_EXTRACT);
        cp.put("miner:r3", new GraphState(List.of(UserMessage.from("挖掘")), extra));

        GraphState result = run(graph, "miner:r3", List.of(),
                Map.of(MinerState.CONTINUE_RUN, true), new ArrayList<>());
        assertTrue(MinerState.finished(result));
        Set<String> names = MinerState.records(result).stream()
                .map(r -> MinerState.str(r, "name")).collect(Collectors.toSet());
        assertEquals(Set.of("张三", "李四"), names);
        assertEquals(1, model.received.size(), "张三从旁路快照收割，零重复消耗");
    }

    @Test
    void emptyRecordsReportDoesNotWriteArtifactsOrMarkFinished(@TempDir Path tmp) {
        ScriptedModel model = new ScriptedModel(seedPlan(), candidateList());
        CompiledGraph graph = MinerGraphs.buildMinerGraph(context(settings(tmp.resolve("artifacts")),
                model, new InMemoryCheckpointer(), List.of(searchTool(), fetchTool("正文")), null));
        GraphState result = run(graph, "miner:empty", List.of(UserMessage.from("挖掘")),
                Map.of(), new ArrayList<>());
        assertFalse(MinerState.finished(result));
        assertFalse(Files.exists(tmp.resolve("artifacts").resolve("empty")));
        String finalText = io.github.paopaonb666.agentbase.core.context.ContextEngine
                .contentText((AiMessage) result.messages().get(result.messages().size() - 1));
        assertTrue(finalText.contains("挖掘失败"), finalText);
        assertEquals(MinerState.STAGE_DONE, MinerState.stage(result));
    }

    @Test
    void thinExtractRetryFillsSkeletonRecord(@TempDir Path tmp) {
        ScriptedModel model = new ScriptedModel(
                seedPlan(),
                candidateList(candidate("张三", "清华大学", "https://a.edu/x")),
                "{\"name\":\"张三\",\"confidence\":\"中\"}",
                record("张三", "清华大学", "2018", "高"));
        CompiledGraph graph = MinerGraphs.buildMinerGraph(context(settings(tmp.resolve("artifacts")),
                model, new InMemoryCheckpointer(),
                List.of(searchTool(), fetchTool("正文：张三，教授")), null));
        GraphState result = run(graph, "miner:thin", List.of(UserMessage.from("挖掘")),
                Map.of(), new ArrayList<>());
        assertEquals(4, model.received.size(), "薄记录触发一次补搜重抽");
        Map<String, Object> record = MinerState.records(result).get(0);
        assertEquals("清华大学", MinerState.str(record, "unit"));
        assertEquals("2018", MinerState.str(record, "year"));
        assertTrue(MinerState.str(record, "notes").contains("首源信息不足，已补搜一次"));
    }

    @Test
    void fetchFailureDegradesToSearchSnippets(@TempDir Path tmp) {
        ScriptedModel model = new ScriptedModel(
                seedPlan(),
                candidateList(candidate("张三", "清华大学", "https://a.edu/x")),
                record("张三", "清华大学", "2018", "高"));
        AgentTool failingFetch = tool("web_fetch", args -> {
            throw new RuntimeException("network down");
        });
        CompiledGraph graph = MinerGraphs.buildMinerGraph(context(settings(tmp.resolve("artifacts")),
                model, new InMemoryCheckpointer(), List.of(searchTool(), failingFetch), null));
        GraphState result = run(graph, "miner:degrade", List.of(UserMessage.from("挖掘")),
                Map.of(), new ArrayList<>());
        Map<String, Object> record = MinerState.records(result).get(0);
        assertTrue(MinerState.str(record, "notes").contains("正文抓取失败，降级为搜索摘要抽取"));
        assertTrue(MinerState.errors(result).stream()
                .anyMatch(e -> e.contains("正文抓取失败")));
    }

    @Test
    void sameUrlFetchIsSharedAcrossCandidates(@TempDir Path tmp) {
        AtomicInteger fetchCalls = new AtomicInteger();
        AgentTool countingFetch = tool("web_fetch", args -> {
            fetchCalls.incrementAndGet();
            return "正文：张三 2018 年入选；李四 2019 年入选";
        });
        ScriptedModel model = new ScriptedModel(
                seedPlan(),
                candidateList(
                        candidate("张三", "清华大学", "https://a.edu/x"),
                        candidate("李四", "北京大学", "https://a.edu/x/")),
                record("张三", "清华大学", "2018", "高"),
                record("李四", "北京大学", "2019", "高"));
        CompiledGraph graph = MinerGraphs.buildMinerGraph(context(settings(tmp.resolve("artifacts")),
                model, new InMemoryCheckpointer(), List.of(searchTool(), countingFetch), null));
        GraphState result = run(graph, "miner:shared", List.of(UserMessage.from("挖掘")),
                Map.of(), new ArrayList<>());
        assertEquals(2, MinerState.records(result).size());
        assertEquals(1, fetchCalls.get(), "同 URL（归一后）只抓取一次");
    }
}
