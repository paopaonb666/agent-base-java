package io.github.paopaonb666.agentbase.extensions.runqueue;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.ShutdownListener;
import com.rabbitmq.client.ShutdownSignalException;
import org.mockito.ArgumentCaptor;
import io.github.paopaonb666.agentbase.core.config.Secret;
import io.github.paopaonb666.agentbase.core.config.Settings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W3 RunQueueConsumer：手动 ack、失败仍 ack、无 task_idempotency/重试/DLQ、自有 channel。 */
class RunQueueConsumerTest {

    private static Settings.RunSettings settings() {
        Settings.RunSettings s = new Settings.RunSettings();
        s.queueUrl = Secret.of("amqp://guest:guest@127.0.0.1:5672/%2F");
        s.workerConcurrency = 2;
        return s;
    }

    @AfterEach
    void tearDown() {
        io.github.paopaonb666.agentbase.core.run.RunHealth.reset();
    }

    @Test
    void processDeliveryParsesRunIdAndAcksAfterHandler() throws Exception {
        Settings.RunSettings s = settings();
        List<String> seen = new ArrayList<>();
        RunQueueConsumer consumer = new RunQueueConsumer(s, seen::add);
        Channel channel = Mockito.mock(Channel.class);
        Mockito.when(channel.isOpen()).thenReturn(true);
        consumer.processDelivery(channel, 7L, "{\"run_id\":\"run-1\"}");
        assertEquals(List.of("run-1"), seen);
        Mockito.verify(channel).basicAck(7L, false);
        assertEquals("run-2", RunQueueConsumer.parseRunId("{\"run_id\":\"run-2\"}"));
        assertNull(RunQueueConsumer.parseRunId("not-json"));
    }

    @Test
    void handlerFailureOrMissingRunIdStillAcksWithoutRetryOrDlq() throws Exception {
        RunQueueConsumer consumer = new RunQueueConsumer(settings(), runId -> {
            throw new IllegalStateException("boom");
        });
        Channel channel = Mockito.mock(Channel.class);
        Mockito.when(channel.isOpen()).thenReturn(true);
        consumer.processDelivery(channel, 11L, "{\"run_id\":\"run-1\"}");
        Mockito.verify(channel).basicAck(11L, false);
        Mockito.verify(channel, Mockito.never()).basicNack(Mockito.anyLong(), Mockito.anyBoolean(),
                Mockito.anyBoolean());
        consumer.processDelivery(channel, 12L, "{}");
        Mockito.verify(channel).basicAck(12L, false);
        Mockito.verify(channel, Mockito.never()).basicReject(Mockito.anyLong(), Mockito.anyBoolean());
    }

    @Test
    void startDeclaresRunTopologyWithOwnChannelAndManualAck() throws Exception {
        Settings.RunSettings s = settings();
        ConnectionFactory factory = Mockito.mock(ConnectionFactory.class);
        Connection connection = Mockito.mock(Connection.class);
        Channel channel = Mockito.mock(Channel.class);
        Mockito.when(factory.newConnection("agent-base-run-worker")).thenReturn(connection);
        Mockito.when(connection.createChannel()).thenReturn(channel);
        Mockito.when(channel.basicConsume(Mockito.eq(s.queueName), Mockito.eq(false),
                Mockito.any())).thenReturn("ctag");
        Mockito.when(channel.isOpen()).thenReturn(true);
        RunQueueConsumer consumer = new RunQueueConsumer(s, runId -> { }, factory);
        consumer.start();
        assertTrue(consumer.isRunning());
        Mockito.verify(channel).basicQos(2);
        Mockito.verify(channel).exchangeDeclare(RunQueuePublisher.EXCHANGE,
                com.rabbitmq.client.BuiltinExchangeType.DIRECT, true);
        Mockito.verify(channel).queueDeclare(s.queueName, true, false, false, null);
        Mockito.verify(channel).queueBind(s.queueName, RunQueuePublisher.EXCHANGE,
                RunQueuePublisher.ROUTING_KEY);
        Mockito.verify(channel).basicConsume(Mockito.eq(s.queueName), Mockito.eq(false), Mockito.any());
        consumer.close();
        Mockito.verify(channel).basicCancel("ctag");
    }
    @Test
    void stopConsumingCancelsDeliveryWithoutClosingChannelAndIsIdempotent() throws Exception {
        Settings.RunSettings s = settings();
        ConnectionFactory factory = Mockito.mock(ConnectionFactory.class);
        Connection connection = Mockito.mock(Connection.class);
        Channel channel = Mockito.mock(Channel.class);
        Mockito.when(factory.newConnection("agent-base-run-worker")).thenReturn(connection);
        Mockito.when(connection.createChannel()).thenReturn(channel);
        Mockito.when(channel.basicConsume(Mockito.eq(s.queueName), Mockito.eq(false),
                Mockito.any())).thenReturn("ctag");
        Mockito.when(channel.isOpen()).thenReturn(true);
        RunQueueConsumer consumer = new RunQueueConsumer(s, runId -> { }, factory);
        consumer.start();
        assertTrue(consumer.isRunning());

        consumer.stopConsuming();
        assertTrue(!consumer.isRunning());
        Mockito.verify(channel, Mockito.times(1)).basicCancel("ctag");
        Mockito.verify(channel, Mockito.never()).close();

        consumer.stopConsuming();
        Mockito.verify(channel, Mockito.times(2)).basicCancel("ctag");
        consumer.close();
        Mockito.verify(channel, Mockito.atLeastOnce()).basicCancel("ctag");
        Mockito.verify(channel).close();
    }


    @Test
    void reconnectsAfterConnectionShutdown() throws Exception {
        Settings.RunSettings s = settings();
        ConnectionFactory factory = Mockito.mock(ConnectionFactory.class);
        Connection conn1 = Mockito.mock(Connection.class);
        Connection conn2 = Mockito.mock(Connection.class);
        Channel ch1 = Mockito.mock(Channel.class);
        Channel ch2 = Mockito.mock(Channel.class);
        Mockito.when(factory.newConnection("agent-base-run-worker")).thenReturn(conn1, conn2);
        Mockito.when(conn1.createChannel()).thenReturn(ch1);
        Mockito.when(conn2.createChannel()).thenReturn(ch2);
        Mockito.when(ch1.basicConsume(Mockito.eq(s.queueName), Mockito.eq(false), Mockito.any()))
                .thenReturn("ctag1");
        Mockito.when(ch2.basicConsume(Mockito.eq(s.queueName), Mockito.eq(false), Mockito.any()))
                .thenReturn("ctag2");
        Mockito.when(ch1.isOpen()).thenReturn(true);
        Mockito.when(ch2.isOpen()).thenReturn(true);
        ArgumentCaptor<ShutdownListener> listener = ArgumentCaptor.forClass(ShutdownListener.class);
        RunQueueConsumer consumer = new RunQueueConsumer(s, runId -> { }, factory);
        consumer.start();
        Mockito.verify(conn1).addShutdownListener(listener.capture());
        listener.getValue().shutdownCompleted(Mockito.mock(ShutdownSignalException.class));
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try {
                Mockito.verify(factory, Mockito.times(2)).newConnection("agent-base-run-worker");
                break;
            } catch (AssertionError notYet) {
                Thread.sleep(50);
            }
        }
        assertTrue(consumer.isRunning());
        Mockito.verify(factory, Mockito.times(2)).newConnection("agent-base-run-worker");
        consumer.close();
        Mockito.verify(ch2).close();
    }
}
