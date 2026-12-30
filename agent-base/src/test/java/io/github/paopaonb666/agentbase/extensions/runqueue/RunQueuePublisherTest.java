package io.github.paopaonb666.agentbase.extensions.runqueue;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import io.github.paopaonb666.agentbase.core.config.Secret;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.run.RunOutboxEvent;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** W3 RunQueuePublisher：独立交换机/队列、持久化消息、message_id=event_id、confirm 超时。 */
class RunQueuePublisherTest {

    private static Settings.RunSettings settings() {
        Settings.RunSettings s = new Settings.RunSettings();
        s.queueUrl = Secret.of("amqp://guest:guest@127.0.0.1:5672/%2F");
        return s;
    }

    private static RunOutboxEvent event(String id) {
        return new RunOutboxEvent(id, "run.execute", "{\"run_id\":\"r-" + id + "\"}", "inflight",
                0, Instant.now(), Instant.now(), null, "relay", Instant.now());
    }

    @Test
    void publishDeclaresTopologySendsPersistentConfirmMessage() throws Exception {
        ConnectionFactory factory = Mockito.mock(ConnectionFactory.class);
        Connection connection = Mockito.mock(Connection.class);
        Channel channel = Mockito.mock(Channel.class);
        Mockito.when(factory.newConnection("agent-base-run-relay")).thenReturn(connection);
        Mockito.when(connection.createChannel()).thenReturn(channel);
        Mockito.when(channel.isOpen()).thenReturn(true);
        Mockito.when(connection.isOpen()).thenReturn(true);
        RunQueuePublisher publisher = new RunQueuePublisher(settings(), factory);
        RunOutboxEvent e = event("e1");
        publisher.publish(e);
        Mockito.verify(channel).confirmSelect();
        Mockito.verify(channel).exchangeDeclare(RunQueuePublisher.EXCHANGE,
                com.rabbitmq.client.BuiltinExchangeType.DIRECT, true);
        Mockito.verify(channel).queueDeclare("agent-base.runs.execute", true, false, false, null);
        Mockito.verify(channel).queueBind("agent-base.runs.execute", RunQueuePublisher.EXCHANGE,
                RunQueuePublisher.ROUTING_KEY);
        ArgumentCaptor<AMQP.BasicProperties> props = ArgumentCaptor.forClass(AMQP.BasicProperties.class);
        ArgumentCaptor<byte[]> body = ArgumentCaptor.forClass(byte[].class);
        Mockito.verify(channel).basicPublish(Mockito.eq(RunQueuePublisher.EXCHANGE),
                Mockito.eq(RunQueuePublisher.ROUTING_KEY), Mockito.eq(false), props.capture(),
                body.capture());
        assertEquals("e1", props.getValue().getMessageId());
        assertEquals(2, props.getValue().getDeliveryMode());
        assertEquals("application/json", props.getValue().getContentType());
        assertEquals(e.payloadJson(), new String(body.getValue(), StandardCharsets.UTF_8));
        Mockito.verify(channel).waitForConfirmsOrDie(5000L);
        publisher.close();
        Mockito.verify(channel).close();
        Mockito.verify(connection).close();
    }

    @Test
    void publishFailureClosesChannelAndReconnectsOnNextPublish() throws Exception {
        ConnectionFactory factory = Mockito.mock(ConnectionFactory.class);
        Connection c1 = Mockito.mock(Connection.class);
        Channel ch1 = Mockito.mock(Channel.class);
        Connection c2 = Mockito.mock(Connection.class);
        Channel ch2 = Mockito.mock(Channel.class);
        Mockito.when(factory.newConnection("agent-base-run-relay")).thenReturn(c1, c2);
        Mockito.when(c1.createChannel()).thenReturn(ch1);
        Mockito.when(c2.createChannel()).thenReturn(ch2);
        Mockito.when(ch1.isOpen()).thenReturn(true);
        Mockito.when(ch2.isOpen()).thenReturn(true);
        Mockito.when(c1.isOpen()).thenReturn(true);
        Mockito.when(c2.isOpen()).thenReturn(true);
        Mockito.doThrow(new IOException("confirm timeout")).when(ch1).waitForConfirmsOrDie(5000L);
        RunQueuePublisher publisher = new RunQueuePublisher(settings(), factory);
        boolean failed = false;
        try {
            publisher.publish(event("e1"));
        } catch (IOException e) {
            failed = true;
        }
        assertEquals(true, failed);
        Mockito.verify(ch1).close();
        Mockito.verify(c1).close();
        publisher.publish(event("e2"));
        Mockito.verify(ch2).waitForConfirmsOrDie(5000L);
        publisher.close();
    }
}
