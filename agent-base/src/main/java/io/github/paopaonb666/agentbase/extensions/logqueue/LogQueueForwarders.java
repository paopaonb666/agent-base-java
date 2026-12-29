package io.github.paopaonb666.agentbase.extensions.logqueue;

import io.github.paopaonb666.agentbase.core.config.Settings;

/** 日志外送装配入口（ADR-015）：未启用返回 null（不建连、不起线程）。 */
public final class LogQueueForwarders {

    private LogQueueForwarders() {}

    public static LogQueueForwarder build(Settings.LogQueueSettings settings) {
        if (settings == null || !settings.enabled) {
            return null;
        }
        try {
            Class.forName("com.rabbitmq.client.ConnectionFactory");
        } catch (ClassNotFoundException e) {
            throw new LogQueueError("log-queue: RabbitMQ client is not available (com.rabbitmq:amqp-client)");
        }
        return new LogQueueForwarder(settings, new RabbitMqPublisher(settings));
    }

    /** 测试装配缝：注入替身发布端；未启用仍返回 null。 */
    static LogQueueForwarder build(Settings.LogQueueSettings settings, LogQueuePublisher publisher) {
        if (settings == null || !settings.enabled) {
            return null;
        }
        return new LogQueueForwarder(settings, publisher);
    }
}
