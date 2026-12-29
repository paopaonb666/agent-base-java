package io.github.paopaonb666.agentbase.extensions.taskqueue;

import java.util.Map;

/** 一条待处理的任务投递（worker 消费面）。 */
public record TaskMessage(long deliveryTag, String taskType, Map<String, Object> payload,
                          String messageId, Map<String, Object> headers, int attempt, String body) {
}
