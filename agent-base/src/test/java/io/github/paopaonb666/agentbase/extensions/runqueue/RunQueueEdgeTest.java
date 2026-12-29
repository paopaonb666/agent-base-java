package io.github.paopaonb666.agentbase.extensions.runqueue;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.DefaultConsumer;
import com.rabbitmq.client.Envelope;
import io.github.paopaonb666.agentbase.core.config.Secret;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.run.RunOutboxEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W6 runqueue 覆盖补强：重连/失败/关闭/投递异常与连接工厂校验。 */
class RunQueueEdgeTest {

    private static Settings.RunSettings settings() {
        Settings.RunSettings s = new Settings.RunSettings();
        s.queueUrl = Secret.of("amqp://guest:guest@127.0.0.1:5672/%2F");
        s.workerConcurrency = 1;
        return s;
    }

    private static RunOutboxEvent event(String id) {
        return new RunOutboxEvent(id, "run.execute", "{\"run_id\":\"r\"}", "inflight",
                0, Instant.now(), Instant.now(), null, "relay", Instant.now());
    }

    @AfterEach
    void tearDown() {
        io.github.paopaonb666.agentbase.core.run.RunHealth.reset();
    }

    @Test
    void connectionFactoryValidatesUrlAndBuildsDaemonThreadFactory() {
        ConnectionFactory valid = RunQueuePublisher.connectionFactory(settings());
        assertNotNull(valid.getThreadFactory());
        Thread t = valid.getThreadFactory().newThread(() -> { });
        assertEquals("run-queue-amqp", t.getName());
        assertTrue(t.isDaemon());
        Settings.RunSettings bad = settings();
        bad.queueUrl = Secret.of("not-a-valid-amqp-url");
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> RunQueuePublisher.connectionFactory(bad));
        assertTrue(e.getMessage().contains("invalid RUN_QUEUE_URL"));
    }

    @Test
    void publisherReusesOpenConnectionReconnectsOnClosedChannelAndHandlesTimeout() throws Exception {
        ConnectionFactory factory = Mockito.mock(ConnectionFactory.class);
        Connection c1 = Mockito.mock(Connection.class);
        Connection c2 = Mockito.mock(Connection.class);
        Channel ch1 = Mockito.mock(Channel.class);
        Channel ch2 = Mockito.mock(Channel.class);
        Mockito.when(factory.newConnection("agent-base-run-relay")).thenReturn(c1, c2);
        Mockito.when(c1.createChannel()).thenReturn(ch1);
        Mockito.when(c2.createChannel()).thenReturn(ch2);
        Mockito.when(c1.isOpen()).thenReturn(true);
        Mockito.when(c2.isOpen()).thenReturn(true);
        Mockito.when(ch1.isOpen()).thenReturn(true, false);
        Mockito.when(ch2.isOpen()).thenReturn(true);
        RunQueuePublisher publisher = new RunQueuePublisher(settings(), factory);
        assertThrows(NullPointerException.class, () -> publisher.publish(null));
        publisher.publish(event("e1"));
        publisher.publish(event("e2"));
        Mockito.verify(factory, Mockito.times(1)).newConnection("agent-base-run-relay");
        publisher.publish(event("e3"));
        Mockito.verify(factory, Mockito.times(2)).newConnection("agent-base-run-relay");
        Mockito.verify(c1).close();
        Mockito.verify(ch1).close();
        Mockito.doThrow(new TimeoutException("confirm timeout"))
                .when(ch2).waitForConfirmsOrDie(5000L);
        assertThrows(TimeoutException.class, () -> publisher.publish(event("e4")));
        Mockito.verify(c2).close();
        publisher.close();
        publisher.close();
    }

    @Test
    void publisherCloseToleratesNullChannelAndConnection() {
        RunQueuePublisher publisher = new RunQueuePublisher(settings());
        publisher.close();
    }

    @Test
    void consumerStartFailureWrapsIoAndRethrowsRuntimeAndStartIsIdempotent() throws Exception {
        ConnectionFactory factory = Mockito.mock(ConnectionFactory.class);
        Mockito.when(factory.newConnection("agent-base-run-worker"))
                .thenThrow(new IOException("refused"));
        RunQueueConsumer ioFail = new RunQueueConsumer(settings(), runId -> { }, factory);
        IllegalStateException wrapped = assertThrows(IllegalStateException.class, ioFail::start);
        assertTrue(wrapped.getMessage().contains("start failed"));
        assertFalse(ioFail.isRunning());

        ConnectionFactory factory2 = Mockito.mock(ConnectionFactory.class);
        Mockito.when(factory2.newConnection("agent-base-run-worker"))
                .thenThrow(new IllegalStateException("boom"));
        RunQueueConsumer rtFail = new RunQueueConsumer(settings(), runId -> { }, factory2);
        IllegalStateException re = assertThrows(IllegalStateException.class, rtFail::start);
        assertEquals("boom", re.getMessage());

        ConnectionFactory okFactory = Mockito.mock(ConnectionFactory.class);
        Connection conn = Mockito.mock(Connection.class);
        Channel ch = Mockito.mock(Channel.class);
        Mockito.when(okFactory.newConnection("agent-base-run-worker")).thenReturn(conn);
        Mockito.when(conn.createChannel()).thenReturn(ch);
        Mockito.when(ch.basicConsume(Mockito.eq(settings().queueName), Mockito.eq(false),
                Mockito.any())).thenReturn("ctag");
        Mockito.when(ch.isOpen()).thenReturn(true);
        RunQueueConsumer ok = new RunQueueConsumer(settings(), runId -> { }, okFactory);
        ok.start();
        ok.start();
        Mockito.verify(okFactory, Mockito.times(1)).newConnection("agent-base-run-worker");
        ok.close();
        assertFalse(ok.isRunning());
    }

    @Test
    void consumerDeliveryCallbacksAndCloseErrorPathsAreContained() throws Exception {
        Settings.RunSettings s = settings();
        ConnectionFactory factory = Mockito.mock(ConnectionFactory.class);
        Connection conn = Mockito.mock(Connection.class);
        Channel ch = Mockito.mock(Channel.class);
        Mockito.when(factory.newConnection("agent-base-run-worker")).thenReturn(conn);
        Mockito.when(conn.createChannel()).thenReturn(ch);
        ArgumentCaptor<DefaultConsumer> consumerCaptor = ArgumentCaptor.forClass(DefaultConsumer.class);
        Mockito.when(ch.basicConsume(Mockito.eq(s.queueName), Mockito.eq(false),
                consumerCaptor.capture())).thenReturn("ctag");
        Mockito.when(ch.isOpen()).thenReturn(true);
        Mockito.doThrow(new IOException("cancel boom")).when(ch).basicCancel("ctag");
        AtomicInteger handled = new AtomicInteger();
        RunQueueConsumer consumer = new RunQueueConsumer(s, runId -> handled.incrementAndGet(), factory);
        consumer.start();
        DefaultConsumer deliveryConsumer = consumerCaptor.getValue();
        Envelope envelope = new Envelope(1L, false, "agent-base.runs", RunQueuePublisher.ROUTING_KEY);
        deliveryConsumer.handleDelivery("ctag", envelope, null,
                "{\"run_id\":\"r-1\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        long deadline = System.currentTimeMillis() + 3000;
        while (handled.get() == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(1, handled.get());
        consumer.close();
        // close 后投递直接忽略（running=false）
        deliveryConsumer.handleDelivery("ctag", envelope, null, new byte[0]);

        // 通道关闭时跳过 ack；basicAck 抛 IOException 被吞掉
        Channel closedCh = Mockito.mock(Channel.class);
        Mockito.when(closedCh.isOpen()).thenReturn(false);
        consumer.processDelivery(closedCh, 2L, "{\"run_id\":\"\"}");
        Channel ackFailCh = Mockito.mock(Channel.class);
        Mockito.when(ackFailCh.isOpen()).thenReturn(true);
        Mockito.doThrow(new IOException("ack boom")).when(ackFailCh).basicAck(3L, false);
        consumer.processDelivery(ackFailCh, 3L, "{}");
        consumer.processDelivery(null, 4L, "{\"run_id\":\"r-2\"}");
        assertEquals("x", RunQueueConsumer.parseRunId("{\"run_id\":\"x\"}"));
        assertEquals(null, RunQueueConsumer.parseRunId("{\"run_id\":null}"));
    }

    @Test
    void consumerCloseWithoutStartIsSafe() {
        RunQueueConsumer consumer = new RunQueueConsumer(settings(), runId -> { });
        consumer.close();
        assertFalse(consumer.isRunning());
    }
}
