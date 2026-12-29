package io.github.paopaonb666.agentbase.extensions.taskqueue;

/** 任务处理器：按 task_type 分派；抛异常触发重试/DLQ。 */
@FunctionalInterface
public interface TaskHandler {
    void handle(TaskMessage message) throws Exception;
}
