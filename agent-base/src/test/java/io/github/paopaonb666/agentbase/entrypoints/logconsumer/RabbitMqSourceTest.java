package io.github.paopaonb666.agentbase.entrypoints.logconsumer;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.BuiltinExchangeType;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.Consumer;
import com.rabbitmq.client.Envelope;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.extensions.logqueue.LogQueueError;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** RabbitMQ 消费端适配器：拓扑/prefetch、批量取消息、ack/nack 与关闭清理。 */
class RabbitMqSourceTest {

    private static Settings.LogQueueSettings settings() {
        return new Settings().logQueue;
    }

    private static final class Fixture {
        final ConnectionFactory factory = mock(ConnectionFactory.class);
        final Connection connection = mock(Connection.class);
        final Channel channel = mock(Channel.class);
        final RabbitMqSource source;

        Fixture() throws Exception {
            when(factory.newConnection(anyString())).thenReturn(connection);
            when(connection.createChannel()).thenReturn(channel);
            when(connection.isOpen()).thenReturn(true);
            when(channel.isOpen()).thenReturn(true);
            source = new RabbitMqSource(settings(), 3, factory);
        }

        Consumer openAndCaptureConsumer() throws Exception {
            source.open();
            ArgumentCaptor<Consumer> captor = ArgumentCaptor.forClass(Consumer.class);
            verify(channel, times(1)).basicConsume(eq("agent-base.logs.app"), eq(false), captor.capture());
            return captor.getValue();
        }
    }

    private static void deliver(Consumer consumer, long tag, String body, String messageId) throws Exception {
        AMQP.BasicProperties props = new AMQP.BasicProperties.Builder().messageId(messageId).build();
        consumer.handleDelivery("ctag", new Envelope(tag, false, "agent-base.logs", "app"),
                props, body.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void openDeclaresTopologyAndSetsPrefetch() throws Exception {
        Fixture f = new Fixture();
        f.source.open();
        verify(f.channel).exchangeDeclare("agent-base.logs", BuiltinExchangeType.DIRECT, true);
        verify(f.channel).queueDeclare("agent-base.logs.app", true, false, false, null);
        verify(f.channel).queueBind("agent-base.logs.app", "agent-base.logs", "app");
        verify(f.channel).basicQos(3);
        verify(f.channel).basicConsume(eq("agent-base.logs.app"), eq(false), any(Consumer.class));
        f.source.close();
        verify(f.channel).close();
        verify(f.connection).close();
    }

    @Test
    void fetchBatchesPublishedMessagesAndAcksOrNacks() throws Exception {
        Fixture f = new Fixture();
        Consumer consumer = f.openAndCaptureConsumer();
        for (int i = 1; i <= 5; i++) {
            deliver(consumer, i, "m" + i, "mid-" + i);
        }
        List<Message> first = f.source.fetch(1.0);
        List<Message> second = f.source.fetch(1.0);
        assertEquals(List.of("m1", "m2", "m3"), first.stream().map(Message::body).toList());
        assertEquals(List.of("m4", "m5"), second.stream().map(Message::body).toList());
        assertEquals(List.of(1L, 2L, 3L), first.stream().map(Message::deliveryTag).toList());
        f.source.ack(first);
        f.source.nack(second);
        verify(f.channel).basicAck(1L, false);
        verify(f.channel).basicAck(2L, false);
        verify(f.channel).basicAck(3L, false);
        verify(f.channel).basicNack(4L, false, true);
        verify(f.channel).basicNack(5L, false, true);
    }

    @Test
    void fetchRaisesWhenConnectionDropped() throws Exception {
        Fixture f = new Fixture();
        f.openAndCaptureConsumer();
        when(f.connection.isOpen()).thenReturn(false);
        RuntimeException error = assertThrows(RuntimeException.class, () -> f.source.fetch(0.01));
        assertTrue(error.getMessage().contains("closed"), error.getMessage());
    }

    @Test
    void requiresOpenChannel() {
        RabbitMqSource source = new RabbitMqSource(settings(), 3);
        LogQueueError ackError = assertThrows(LogQueueError.class, () -> source.ack(List.of(new Message(1, "x"))));
        assertTrue(ackError.getMessage().contains("not open"), ackError.getMessage());
        LogQueueError nackError = assertThrows(LogQueueError.class, () -> source.nack(List.of(new Message(1, "x"))));
        assertTrue(nackError.getMessage().contains("not open"), nackError.getMessage());
    }

    @Test
    void openFailureReleasesConnection() throws Exception {
        ConnectionFactory factory = mock(ConnectionFactory.class);
        Connection connection = mock(Connection.class);
        Channel channel = mock(Channel.class);
        when(factory.newConnection(anyString())).thenReturn(connection);
        when(connection.createChannel()).thenReturn(channel);
        doThrow(new IOException("declare_error")).when(channel)
                .exchangeDeclare(anyString(), any(BuiltinExchangeType.class), anyBoolean());
        RabbitMqSource source = new RabbitMqSource(settings(), 3, factory);
        assertThrows(RuntimeException.class, source::open);
        verify(channel).close();
        verify(connection).close();
    }

    @Test
    void closeDiscardsStaleDeliveries() throws Exception {
        Fixture f = new Fixture();
        Consumer consumer = f.openAndCaptureConsumer();
        deliver(consumer, 1, "a", "mid-1");
        deliver(consumer, 2, "b", "mid-2");
        List<Message> first = f.source.fetch(1.0);
        assertEquals(2, first.size());
        f.source.close();
        f.source.open();
        assertTrue(f.source.fetch(0.01).isEmpty());
    }

    @Test
    void messageIdFallsBackToBodyHash() throws Exception {
        Fixture f = new Fixture();
        Consumer consumer = f.openAndCaptureConsumer();
        deliver(consumer, 1, "hello", null);
        List<Message> batch = f.source.fetch(1.0);
        assertEquals(1, batch.size());
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] hash = digest.digest("hello".getBytes(StandardCharsets.UTF_8));
        StringBuilder expected = new StringBuilder();
        for (byte b : hash) {
            expected.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        }
        assertEquals(expected.toString(), batch.get(0).messageId());
    }

    @Test
    void reopenClosesPreviousConnection() throws Exception {
        Fixture f = new Fixture();
        f.source.open();
        f.source.open();
        verify(f.channel, times(1)).close();
        verify(f.connection, times(1)).close();
    }
}
