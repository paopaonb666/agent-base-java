package io.github.paopaonb666.agentbase.extensions.scheduler;

import java.util.LinkedHashMap;
import java.util.Map;

/** 一个声明式任务条目（SCHEDULER_JOBS_JSON 的元素）。 */
public record SchedulerJob(String name, String type, Map<String, Object> schedule,
                           Map<String, Object> params) {
    public SchedulerJob {
        schedule = schedule == null ? Map.of() : java.util.Collections.unmodifiableMap(
                new LinkedHashMap<>(schedule));
        params = params == null ? Map.of() : java.util.Collections.unmodifiableMap(
                new LinkedHashMap<>(params));
    }
}
