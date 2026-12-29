package io.github.paopaonb666.agentbase.extensions.taskqueue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.langchain4j.data.message.ChatMessage;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.ThreadId;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.RunConfig;
import io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileInfo;
import io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileStore;
import io.github.paopaonb666.agentbase.extensions.scheduler.SchedulerJobs;

/** 任务处理器注册表（WP3 条目 61）：与调度器内置任务对齐。 */
public final class TaskHandlers {

    private static final Logger LOG = LoggerFactory.getLogger(TaskHandlers.class);

    private TaskHandlers() {}

    public static Map<String, TaskHandler> build(AgentRuntime runtime) {
        Map<String, TaskHandler> handlers = new LinkedHashMap<>();
        handlers.put("memory_capture", message -> memoryCapture(runtime, message.payload()));
        handlers.put("ingest", message -> ingest(runtime, message.payload()));
        handlers.put("scheduler", message -> scheduler(runtime, message.payload()));
        handlers.put("retention", message -> retention(runtime, message.payload()));
        return handlers;
    }

    /**
     * W5：Finalizer 的 memory_capture 派发（复用本类既有 memoryCapture）：
     * 任务队列启用且支持该类型时发布（幂等键由 TaskQueue 侧保证），否则本地执行。
     */
    public static void dispatchCapture(AgentRuntime runtime,
                                       io.github.paopaonb666.agentbase.core.run.RunRecord run) {
        var memory = runtime.memory();
        if (memory == null || !memory.captureReady() || run == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("user_id", run.userId());
        payload.put("agent_id", run.module());
        payload.put("thread_id", run.threadId());
        payload.put("run_id", run.runId());
        var taskQueue = runtime.taskQueue();
        if (taskQueue != null && taskQueue.supports("memory_capture")) {
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("idempotency_key", "capture:" + run.runId());
            taskQueue.publish("memory_capture", payload, headers);
        } else {
            memoryCapture(runtime, payload);
        }
    }

    private static String str(Map<String, Object> payload, String key, String fallback) {
        Object value = payload.get(key);
        return value == null || String.valueOf(value).isEmpty() ? fallback : String.valueOf(value);
    }

    private static void memoryCapture(AgentRuntime runtime, Map<String, Object> payload) {
        var memory = runtime.memory();
        if (memory == null || !memory.captureReady()) {
            LOG.warn("task: memory_capture 跳过（记忆管线不可用）");
            return;
        }
        String userId = str(payload, "user_id", "default");
        String threadId = str(payload, "thread_id", "");
        if (threadId.isEmpty()) {
            throw new TaskQueueError("memory_capture: missing thread_id");
        }
        ThreadId parsed = ThreadId.tryParse(threadId);
        String module = str(payload, "agent_id", parsed == null ? "chat" : parsed.module());
        CompiledGraph graph = runtime.graph(module);
        GraphState snapshot = graph.getState(new RunConfig(threadId, userId,
                runtime.settings().agentRecursionLimit));
        List<ChatMessage> messages = snapshot == null ? List.of() : snapshot.messages();
        if (messages.isEmpty()) {
            return;
        }
        io.github.paopaonb666.agentbase.core.llm.UsageContext.Attribution usageAttr =
                new io.github.paopaonb666.agentbase.core.llm.UsageContext.Attribution(
                        null, userId, module, threadId, "memory_capture", 0, null);
        io.github.paopaonb666.agentbase.core.llm.UsageContext.run(usageAttr,
                () -> memory.captureTurn(userId, module, threadId, messages, false, 0));
    }

    private static void ingest(AgentRuntime runtime, Map<String, Object> payload) {
        var memory = runtime.memory();
        if (memory == null) {
            LOG.warn("task: ingest 跳过（记忆系统未启用）");
            return;
        }
        String fileId = str(payload, "file_id", "");
        String userId = str(payload, "user_id", "default");
        String agentId = str(payload, "agent_id", "chat");
        String threadId = str(payload, "thread_id", "");
        if (fileId.isEmpty()) {
            throw new TaskQueueError("ingest: missing file_id");
        }
        UploadedFileStore store = runtime.fileStore();
        if (store == null) {
            throw new TaskQueueError("ingest: file store unavailable");
        }
        List<UploadedFileInfo> infos = UploadedFileStore.getMany(store, List.of(fileId), UploadedFileStore.Mode.FULL);
        if (infos.isEmpty()) {
            LOG.warn("task: ingest 文件不存在 {}", fileId);
            return;
        }
        String text = infos.get(0).extractedText();
        if (text == null || text.strip().isEmpty()) {
            return;
        }
        memory.ingestDocument(fileId, userId, agentId, text, threadId);
    }

    private static void scheduler(AgentRuntime runtime, Map<String, Object> payload) {
        String jobType = str(payload, "job_type", str(payload, "type", ""));
        Map<String, Object> params = payload.get("params") instanceof Map<?, ?> map
                ? toStringMap(map) : Map.of();
        switch (jobType) {
            case "noop" -> { }
            case "memory_nightly_capture" -> {
                List<String> userIds = new ArrayList<>();
                if (params.get("user_ids") instanceof List<?> list) {
                    for (Object item : list) {
                        if (item != null && !String.valueOf(item).strip().isEmpty()) {
                            userIds.add(String.valueOf(item));
                        }
                    }
                }
                if (userIds.isEmpty()) {
                    userIds.add("default");
                }
                double sinceHours = params.get("since_hours") instanceof Number n ? n.doubleValue() : 24.0;
                SchedulerJobs.runMemoryCapture(runtime, userIds,
                        System.currentTimeMillis() / 1000.0 - sinceHours * 3600.0, false);
            }
            case "miner_batch" -> {
                List<String> goals = new ArrayList<>();
                if (params.get("goals") instanceof List<?> list) {
                    for (Object item : list) {
                        if (item != null) {
                            goals.add(String.valueOf(item));
                        }
                    }
                }
                SchedulerJobs.runMinerBatch(runtime, goals, str(params, "user_id", "default"));
            }
            case "thread_retention" -> SchedulerJobs.runThreadRetention(runtime,
                    Boolean.TRUE.equals(params.get("dry_run")));
            case "audit_retention" -> SchedulerJobs.runAuditRetention(runtime,
                    Boolean.TRUE.equals(params.get("dry_run")));
            default -> throw new TaskQueueError("scheduler: unknown job_type '" + jobType + "'");
        }
    }

    private static void retention(AgentRuntime runtime, Map<String, Object> payload) {
        String kind = str(payload, "kind", "orphans");
        switch (kind) {
            case "orphans" -> {
                UploadedFileStore store = runtime.fileStore();
                if (store != null) {
                    store.purgeOrphans();
                }
            }
            case "thread_retention" -> SchedulerJobs.runThreadRetention(runtime,
                    Boolean.TRUE.equals(payload.get("dry_run")));
            case "audit_retention" -> SchedulerJobs.runAuditRetention(runtime,
                    Boolean.TRUE.equals(payload.get("dry_run")));
            default -> throw new TaskQueueError("retention: unknown kind '" + kind + "'");
        }
    }

    private static Map<String, Object> toStringMap(Map<?, ?> map) {
        Map<String, Object> out = new LinkedHashMap<>();
        map.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }
}
