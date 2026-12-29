package io.github.paopaonb666.agentbase.extensions.scheduler;

/** 调度器持有者（Spring bean：始终可注入，调度器未启用时 scheduler() 为 null）。 */
public final class SchedulerHolder {

    private final Scheduler scheduler;

    public SchedulerHolder(Scheduler scheduler) {
        this.scheduler = scheduler;
    }

    public Scheduler scheduler() {
        return scheduler;
    }

    public void stop() {
        if (scheduler != null) {
            scheduler.stop();
        }
    }
}
