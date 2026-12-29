package io.github.paopaonb666.agentbase.extensions.taskqueue;

/** 任务队列配置/发布/消费类错误。 */
public class TaskQueueError extends RuntimeException {
    public TaskQueueError(String message) { super(message); }
    public TaskQueueError(String message, Throwable cause) { super(message, cause); }
}
