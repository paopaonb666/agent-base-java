package io.github.paopaonb666.agentbase.extensions.logqueue;

/** 日志外送队列的配置/连接类错误（ADR-015）。 */
public class LogQueueError extends RuntimeException {

    public LogQueueError(String message) {
        super(message);
    }

    public LogQueueError(String message, Throwable cause) {
        super(message, cause);
    }
}
