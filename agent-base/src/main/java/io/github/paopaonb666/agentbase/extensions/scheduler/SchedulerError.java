package io.github.paopaonb666.agentbase.extensions.scheduler;

/** 调度器装配失败（任务声明非法、类型未注册、名字重复——启用即承诺）。 */
public final class SchedulerError extends IllegalArgumentException {
    public SchedulerError(String message) {
        super(message);
    }
}
