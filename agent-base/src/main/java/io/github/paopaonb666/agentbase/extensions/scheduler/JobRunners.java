package io.github.paopaonb666.agentbase.extensions.scheduler;

import io.github.paopaonb666.agentbase.core.AgentRuntime;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** 任务类型注册表（进程内；组合根装配，不做动态 import 插件）。 */
public final class JobRunners {

    /** 任务运行器：{@code run(runtime, params) -> 结果摘要}。 */
    @FunctionalInterface
    public interface JobRunner {
        Object run(AgentRuntime runtime, Map<String, Object> params) throws Exception;
    }

    private static final Map<String, JobRunner> RUNNERS = new LinkedHashMap<>();

    static {
        register("noop", (rt, params) -> "ok");
        register("memory_nightly_capture", SchedulerJobs::runMemoryNightlyCapture);
        register("miner_batch", SchedulerJobs::runMinerBatch);
        register("thread_retention", SchedulerJobs::runThreadRetention);
        register("audit_retention", SchedulerJobs::runAuditRetention);
    }

    private JobRunners() {}

    /** 注册任务类型；名字冲突拒绝（注册即覆盖太容易埋雷）。 */
    public static synchronized void register(String typeName, JobRunner runner) {
        if (RUNNERS.containsKey(typeName)) {
            throw new SchedulerError("任务类型已注册：'" + typeName + "'");
        }
        RUNNERS.put(typeName, runner);
    }

    static synchronized JobRunner get(String typeName) {
        return RUNNERS.get(typeName);
    }

    static synchronized boolean has(String typeName) {
        return RUNNERS.containsKey(typeName);
    }

    static synchronized Set<String> names() {
        return Collections.unmodifiableSet(new java.util.TreeSet<>(RUNNERS.keySet()));
    }
}
