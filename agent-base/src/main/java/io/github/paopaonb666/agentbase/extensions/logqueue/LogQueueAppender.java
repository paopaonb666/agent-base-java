package io.github.paopaonb666.agentbase.extensions.logqueue;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;

/**
 * root logger 上的外送 appender（名 {@code agent_base.logqueue}）：
 * 补 request_id → 序列化成一行 JSON → 入有界队列。不碰网络和磁盘，
 * 任何异常都不外抛（外送是旁路，不能拖垮或打断调用方）。
 */
public final class LogQueueAppender extends AppenderBase<ILoggingEvent> {

    private final LogQueueForwarder forwarder;

    LogQueueAppender(LogQueueForwarder forwarder) {
        this.forwarder = forwarder;
        setName(LogQueueForwarder.HANDLER_NAME);
    }

    @Override
    protected void append(ILoggingEvent event) {
        try {
            if (forwarder.isClosed()) {
                return;
            }
            String logger = event.getLoggerName();
            if (logger != null && (logger.equals(LogQueueForwarder.HANDLER_NAME)
                    || logger.startsWith(LogQueueForwarder.HANDLER_NAME + "."))) {
                // 自身记录（重连告警等）只到控制台，不回灌队列。
                return;
            }
            forwarder.offer(ShipFormatter.format(event));
        } catch (Exception e) {
            // 序列化失败等：计一次丢弃，绝不把异常抛回调用 logger 的线程。
            forwarder.countDropped();
        }
    }
}
