package io.github.paopaonb666.agentbase.extensions.logqueue;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.BuiltinExchangeType;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import io.github.paopaonb666.agentbase.core.config.Secret;
import io.github.paopaonb666.agentbase.core.config.Settings;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** RabbitMQ 发布端适配器：拓扑声明、confirm、headers、nack/超时与关闭。 */
class RabbitMqPublisherTest {

    private static Settings.LogQueueSettings settings() {
        return new Settings().logQueue;
    }

    private static final class Fixture {
        final ConnectionFactory factory = mock(ConnectionFactory.class);
        final Connection connection = mock(Connection.class);
        final Channel channel = mock(Channel.class);
        final RabbitMqPublisher publisher;

        Fixture() throws Exception {
            when(factory.newConnection(anyString())).thenReturn(connection);
            when(connection.createChannel()).thenReturn(channel);
            when(connection.isOpen()).thenReturn(true);
            when(channel.isOpen()).thenReturn(true);
            publisher = new RabbitMqPublisher(settings(), factory);
        }
    }

    @Test
    void connectDeclaresTopologyAndConfirms() throws Exception {
        Fixture f = new Fixture();
        f.publisher.connect();
        verify(f.channel).confirmSelect();
        verify(f.channel).exchangeDeclare("agent-base.logs", BuiltinExchangeType.DIRECT, true);
        verify(f.channel).queueDeclare("agent-base.logs.app", true, false, false, null);
        verify(f.channel).queueBind("agent-base.logs.app", "agent-base.logs", "app");
        f.publisher.close();
        verify(f.channel).close();
        verify(f.connection).close();
    }

    @Test
    void publishWaitsForEachConfirmAndSetsProperties() throws Exception {
        Fixture f = new Fixture();
        f.publisher.connect();
        f.publisher.publish(List.of(
                "{\"request_id\":\"rid-1\",\"trace_id\":\"tr-1\",\"message\":\"m\"}",
                "not-json"));
        ArgumentCaptor<AMQP.BasicProperties> props = ArgumentCaptor.forClass(AMQP.BasicProperties.class);
        ArgumentCaptor<byte[]> bodies = ArgumentCaptor.forClass(byte[].class);
        verify(f.channel, times(2)).basicPublish(eq("agent-base.logs"), eq("app"), eq(false),
                props.capture(), bodies.capture());
        verify(f.channel, times(2)).waitForConfirmsOrDie(5000L);
        AMQP.BasicProperties first = props.getAllValues().get(0);
        assertEquals(2, first.getDeliveryMode());
        assertEquals("application/json", first.getContentType());
        assertEquals("agent-base", first.getAppId());
        assertEquals(32, first.getMessageId().length());
        assertNotNull(first.getTimestamp());
        assertEquals(Map.of("request_id", "rid-1", "trace_id", "tr-1"), first.getHeaders());
        AMQP.BasicProperties second = props.getAllValues().get(1);
        assertNull(second.getHeaders());
        assertEquals("not-json", new String(bodies.getAllValues().get(1), java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void publishRaisesOnNack() throws Exception {
        Fixture f = new Fixture();
        f.publisher.connect();
        doThrow(new IOException("nack")).when(f.channel).waitForConfirmsOrDie(anyLong());
        RuntimeException error = assertThrows(RuntimeException.class, () -> f.publisher.publish(List.of("a")));
        assertTrue(error.getMessage().contains("nacked"), error.getMessage());
    }

    @Test
    void publishRaisesOnConfirmTimeout() throws Exception {
        Fixture f = new Fixture();
        f.publisher.connect();
        doThrow(new TimeoutException("timeout")).when(f.channel).waitForConfirmsOrDie(anyLong());
        RuntimeException error = assertThrows(RuntimeException.class, () -> f.publisher.publish(List.of("a")));
        assertTrue(error.getMessage().contains("no publisher confirm"), error.getMessage());
    }

    @Test
    void publishWithoutConnectRaises() {
        RabbitMqPublisher publisher = new RabbitMqPublisher(settings());
        LogQueueError error = assertThrows(LogQueueError.class, () -> publisher.publish(List.of("a")));
        assertTrue(error.getMessage().contains("not connected"), error.getMessage());
    }

    @Test
    void connectFailureReleasesPartialResources() throws Exception {
        ConnectionFactory factory = mock(ConnectionFactory.class);
        Connection connection = mock(Connection.class);
        Channel channel = mock(Channel.class);
        when(factory.newConnection(anyString())).thenReturn(connection);
        when(connection.createChannel()).thenReturn(channel);
        doThrow(new IOException("declare_error")).when(channel).exchangeDeclare(anyString(), any(BuiltinExchangeType.class), anyBoolean());
        RabbitMqPublisher publisher = new RabbitMqPublisher(settings(), factory);
        assertThrows(RuntimeException.class, publisher::connect);
        verify(channel).close();
        verify(connection).close();
    }

    @Test
    void keepaliveChecksLiveness() throws Exception {
        Fixture f = new Fixture();
        f.publisher.connect();
        f.publisher.keepalive();
        when(f.connection.isOpen()).thenReturn(false);
        RuntimeException error = assertThrows(RuntimeException.class, f.publisher::keepalive);
        assertTrue(error.getMessage().contains("closed"), error.getMessage());
    }

    @Test
    void queueDepthAndReconnectClosePrevious() throws Exception {
        Fixture f = new Fixture();
        f.publisher.connect();
        when(f.channel.queueDeclarePassive("agent-base.logs.app"))
                .thenReturn(new AMQP.Queue.DeclareOk.Builder().queue("agent-base.logs.app")
                        .messageCount(5).consumerCount(1).build());
        assertEquals(5, f.publisher.queueDepth());
        f.publisher.connect();
        verify(f.channel, times(1)).close();
        verify(f.connection, times(1)).close();
        f.publisher.close();
        LogQueueError error = assertThrows(LogQueueError.class, f.publisher::queueDepth);
        assertTrue(error.getMessage().contains("not connected"), error.getMessage());
    }

    @Test
    void closeSwallowsErrorsAndIsIdempotent() throws Exception {
        Fixture f = new Fixture();
        f.publisher.connect();
        doThrow(new IOException("close failed")).when(f.channel).close();
        f.publisher.close();
        f.publisher.close();
    }

    @Test
    void buildConnectionUrlDelegates() {
        Settings.LogQueueSettings s = settings();
        s.url = Secret.of("amqp://u:p@127.0.0.1:5672/%2F");
        s.vhost = "prod";
        assertEquals("amqp://u:p@127.0.0.1:5672/prod", RabbitMqPublisher.buildConnectionUrl(s));
    }
}
