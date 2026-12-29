package io.github.paopaonb666.agentbase.entrypoints.logconsumer;

import java.util.List;

/** 消费端的阻塞式接口；实现在调用线程里等待（测试用替身）。 */
public interface MessageSource {

    void open() throws Exception;

    List<Message> fetch(double timeoutSeconds) throws Exception;

    void ack(List<Message> messages) throws Exception;

    void nack(List<Message> messages) throws Exception;

    void close();
}
