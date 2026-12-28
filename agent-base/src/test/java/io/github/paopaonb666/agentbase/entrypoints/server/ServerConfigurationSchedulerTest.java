package io.github.paopaonb666.agentbase.entrypoints.server;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.extensions.scheduler.SchedulerError;
import io.github.paopaonb666.agentbase.extensions.scheduler.SchedulerHolder;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 调度器装配（ADR-007）：未启用空 holder、启用即启动、关闭即停止、声明非法快速失败。 */
class ServerConfigurationSchedulerTest {

    private static Settings settings(Map<String, String> env) {
        return Settings.load(env, null);
    }

    @Test
    void disabledReturnsEmptyHolder() {
        SchedulerHolder holder = new ServerConfiguration().schedulerHolder(
                settings(Map.of()), null);
        assertNull(holder.scheduler());
        holder.stop();
    }

    @Test
    void enabledWithJobsStartsAndStops() {
        SchedulerHolder holder = new ServerConfiguration().schedulerHolder(settings(Map.of(
                "SCHEDULER_ENABLED", "true",
                "SCHEDULER_JOBS_JSON",
                "[{\"name\":\"tick\",\"type\":\"noop\",\"schedule\":{\"every_seconds\":3600}}]")),
                null);
        assertNotNull(holder.scheduler());
        assertEquals(true, holder.scheduler().status().get("running"));
        holder.stop();
        assertEquals(false, holder.scheduler().status().get("running"));
    }

    @Test
    void invalidJobsFailFast() {
        assertThrows(SchedulerError.class, () -> new ServerConfiguration().schedulerHolder(
                settings(Map.of("SCHEDULER_ENABLED", "true",
                        "SCHEDULER_JOBS_JSON", "not-json")), null));
    }
}
