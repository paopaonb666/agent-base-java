package io.github.paopaonb666.agentbase.extensions.logqueue;

import java.util.List;

/** 发布端的阻塞式接口；四个方法只在后台线程里调用（测试用替身）。 */
public interface LogQueuePublisher {

    /** 建立连接；失败抛异常。 */
    void connect() throws Exception;

    /** 全部确认后才返回；任何失败抛异常，整批视为未送达。 */
    void publish(List<String> messages) throws Exception;

    /** 空闲时驱动心跳；失败抛异常。 */
    void keepalive() throws Exception;

    /** 查询队列 Ready 数；不支持时返回 null。 */
    default Integer queueDepth() throws Exception {
        return null;
    }

    /** 永久失败批次写入死信队列；默认 no-op。 */
    default void deadLetter(List<String> messages, String reason) throws Exception {
    }

    /** 关闭连接；幂等，不抛。 */
    void close();
}
