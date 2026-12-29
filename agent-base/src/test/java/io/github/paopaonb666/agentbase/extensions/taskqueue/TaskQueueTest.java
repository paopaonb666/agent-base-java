package io.github.paopaonb666.agentbase.extensions.taskqueue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;

import io.github.paopaonb666.agentbase.core.config.Secret;
import io.github.paopaonb666.agentbase.core.config.Settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** TaskQueue：拓扑、payload 清洗、连接串、发布/深度/指标（mock AMQP）。 */
class TaskQueueTest {

    private static Settings.TaskQueueSettings defaults() {
        return new Settings.TaskQueueSettings();
    }

    @Test
    void taskQueueNamesAndLookup() {
        Settings.TaskQueueSettings s = defaults();
        assertEquals("tasks.memory_capture", TaskQueue.taskQueueFor(s, "memory_capture"));
        assertEquals("tasks.ingest", TaskQueue.taskQueueFor(s, "ingest"));
        assertEquals("tasks.scheduler", TaskQueue.taskQueueFor(s, "scheduler"));
        assertEquals("tasks.retention", TaskQueue.taskQueueFor(s, "retention"));
        assertThrows(TaskQueueError.class, () -> TaskQueue.taskQueueFor(s, "unknown"));
        assertEquals("retry.ingest.30s", TaskQueue.retryQueueName("ingest", 30));
        assertEquals("dlq.ingest", TaskQueue.dlqName("ingest"));
        assertTrue(new TaskQueue(s).supports("ingest"));
        assertFalse(new TaskQueue(s).supports("unknown"));
        assertFalse(new TaskQueue(s).supports(null));
    }

    @Test
    void sanitizeDropsSensitiveKeysTruncatesAndBoundsDepth() {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("user_id", "u1");
        input.put("password", "p");
        input.put("db_passwd", "p");
        input.put("client_secret", "s");
        input.put("access_token", "t");
        input.put("api_key", "k");
        input.put("apiKey", "k");
        input.put("Authorization", "Bearer x");
        input.put("cookie", "c");
        input.put("long", "x".repeat(2000));
        input.put("number", 42);
        input.put("flag", true);
        input.put("nil", null);
        input.put("object", new Object() {
            @Override public String toString() { return "y".repeat(2000); }
        });
        List<Object> list = new ArrayList<>();
        for (int i = 0; i < 250; i++) {
            list.add(i);
        }
        input.put("list", list);
        Map<String, Object> nested = Map.of("secret", "drop", "ok", "keep");
        input.put("nested", nested);

        @SuppressWarnings("unchecked")
        Map<String, Object> cleaned = (Map<String, Object>) TaskQueue.sanitizeTaskPayload(input);
        assertEquals("u1", cleaned.get("user_id"));
        for (String key : List.of("password", "db_passwd", "client_secret", "access_token",
                "api_key", "apiKey", "Authorization", "cookie")) {
            assertFalse(cleaned.containsKey(key), "敏感键应丢弃：" + key);
        }
        assertEquals(1024, ((String) cleaned.get("long")).length());
        assertEquals(42, cleaned.get("number"));
        assertEquals(true, cleaned.get("flag"));
        assertNull(cleaned.get("nil"));
        assertEquals(1024, ((String) cleaned.get("object")).length());
        assertEquals(200, ((List<?>) cleaned.get("list")).size());
        @SuppressWarnings("unchecked")
        Map<String, Object> cleanedNested = (Map<String, Object>) cleaned.get("nested");
        assertFalse(cleanedNested.containsKey("secret"));
        assertEquals("keep", cleanedNested.get("ok"));

        Object deep = "leaf";
        for (int i = 0; i < 12; i++) {
            deep = Map.of("k", deep);
        }
        assertNotNull(TaskQueue.sanitizeTaskPayload(deep));
    }

    @Test
    void declareTopologyDeclaresExchangesQueuesDlxAndRetryQueues() throws Exception {
        Settings.TaskQueueSettings s = defaults();
        s.retryDelaysSeconds = List.of(10, 60);
        Channel channel = Mockito.mock(Channel.class);
        TaskQueue.declareTopology(channel, s);

        Mockito.verify(channel).exchangeDeclare("agent-base.tasks", com.rabbitmq.client.BuiltinExchangeType.DIRECT, true);
        Mockito.verify(channel).exchangeDeclare("agent-base.events", com.rabbitmq.client.BuiltinExchangeType.TOPIC, true);
        Mockito.verify(channel).exchangeDeclare("agent-base.dlx", com.rabbitmq.client.BuiltinExchangeType.DIRECT, true);
        Mockito.verify(channel).queueDeclare("tasks.memory_capture", true, false, false,
                Map.of("x-dead-letter-exchange", "agent-base.dlx",
                        "x-dead-letter-routing-key", "dlq.memory_capture"));
        Mockito.verify(channel).queueBind("tasks.memory_capture", "agent-base.tasks", "memory_capture");
        Mockito.verify(channel).queueDeclare("dlq.memory_capture", true, false, false, null);
        Mockito.verify(channel).queueBind("dlq.memory_capture", "agent-base.dlx", "dlq.memory_capture");
        Mockito.verify(channel).queueDeclare("retry.memory_capture.10s", true, false, false,
                Map.of("x-message-ttl", 10_000,
                        "x-dead-letter-exchange", "agent-base.tasks",
                        "x-dead-letter-routing-key", "memory_capture"));
        Mockito.verify(channel).queueDeclare("retry.retention.60s", true, false, false,
                Map.of("x-message-ttl", 60_000,
                        "x-dead-letter-exchange", "agent-base.tasks",
                        "x-dead-letter-routing-key", "retention"));
    }

    @Test
    void buildConnectionUrlHandlesOverridesIpv6AndEncoding() {
        Settings.TaskQueueSettings s = defaults();
        s.url = Secret.of("amqp://user:p%40ss@broker:5672/%2F");
        assertEquals("amqp://user:p%40ss@broker:5672/%2F", TaskQueue.buildConnectionUrl(s));

        s.password = Secret.of("new/pass");
        s.vhost = "/tasks";
        assertEquals("amqp://user:new%2Fpass@broker:5672/%2Ftasks", TaskQueue.buildConnectionUrl(s));

        s.url = Secret.of("amqps://[::1]:5671/vh?heartbeat=10#frag");
        s.password = Secret.of("");
        s.vhost = "";
        assertEquals("amqps://[::1]:5671/vh?heartbeat=10#frag", TaskQueue.buildConnectionUrl(s));

        s.url = Secret.of("amqp://broker");
        s.password = Secret.of("pw");
        assertEquals("amqp://guest:pw@broker", TaskQueue.buildConnectionUrl(s));

        s.url = Secret.of("amqp://user@broker");
        s.password = Secret.of("");
        assertEquals("amqp://user@broker", TaskQueue.buildConnectionUrl(s));
    }

    @Test
    void endpointAndConnectionFactoryExposeTargetWithoutCredentials() {
        Settings.TaskQueueSettings s = defaults();
        s.url = Secret.of("amqp://u:p@broker:5673/%2F");
        assertEquals("broker:5673", TaskQueue.endpoint(s));
        s.url = Secret.of("amqps://broker/%2F");
        assertEquals("broker:5671", TaskQueue.endpoint(s));
        s.url = Secret.of("amqp://broker");
        assertEquals("broker:5672", TaskQueue.endpoint(s));
        s.url = Secret.of("not a uri");
        assertEquals("unknown", TaskQueue.endpoint(s));

        s.url = Secret.of("amqp://u:p@broker:5673/%2F");
        ConnectionFactory factory = TaskQueue.connectionFactory(s);
        assertEquals("broker", factory.getHost());
        assertEquals(5673, factory.getPort());
        assertEquals("u", factory.getUsername());
        assertEquals("p", factory.getPassword());
        assertEquals("/", factory.getVirtualHost());
        assertFalse(factory.isAutomaticRecoveryEnabled());
    }

    @Test
    void parseBodyAcceptsEnvelopeAndRejectsInvalidJson() {
        Map<String, Object> parsed = TaskQueue.parseBody(
                "{\"task_type\":\"ingest\",\"payload\":{\"file_id\":\"f1\"},\"message_id\":\"m1\"}");
        assertEquals("ingest", parsed.get("task_type"));
        assertEquals("m1", parsed.get("message_id"));
        assertThrows(TaskQueueError.class, () -> TaskQueue.parseBody("not-json"));
    }

    @Test
    void publishAndPublishEventUseConfirmChannel() throws Exception {
        Settings.TaskQueueSettings s = defaults();
        ConnectionFactory factory = Mockito.mock(ConnectionFactory.class);
        Connection conn = Mockito.mock(Connection.class);
        Channel channel = Mockito.mock(Channel.class);
        Mockito.when(factory.newConnection("agent-base-task-queue")).thenReturn(conn);
        Mockito.when(conn.createChannel()).thenReturn(channel);
        Mockito.when(conn.isOpen()).thenReturn(true);
        Mockito.when(channel.isOpen()).thenReturn(true);

        TaskQueue queue = new TaskQueue(s, factory);
        String id = queue.publish("ingest", Map.of("file_id", "f1", "password", "drop"),
                Map.of("trace_id", "t1", "empty", ""));
        assertNotNull(id);
        assertEquals(1, queue.publishedCount());
        assertEquals("ok", queue.health());
        ArgumentCaptor<AMQP.BasicProperties> props = ArgumentCaptor.forClass(AMQP.BasicProperties.class);
        ArgumentCaptor<byte[]> body = ArgumentCaptor.forClass(byte[].class);
        Mockito.verify(channel).basicPublish(Mockito.eq("agent-base.tasks"), Mockito.eq("ingest"),
                Mockito.eq(false), props.capture(), body.capture());
        assertEquals("agent-base", props.getValue().getAppId());
        assertEquals("application/json", props.getValue().getContentType());
        assertEquals(2, props.getValue().getDeliveryMode());
        assertEquals("ingest", props.getValue().getHeaders().get("task_type"));
        assertEquals("t1", props.getValue().getHeaders().get("trace_id"));
        assertFalse(props.getValue().getHeaders().containsKey("empty"));
        String json = new String(body.getValue(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(json.contains("\"file_id\":\"f1\""));
        assertFalse(json.contains("password"));
        Mockito.verify(channel).confirmSelect();
        Mockito.verify(channel).waitForConfirmsOrDie(5000L);

        String eventId = queue.publishEvent("thread.created", Map.of("thread_id", "t1"));
        assertNotNull(eventId);
        assertEquals(2, queue.publishedCount());
        Mockito.verify(channel).basicPublish(Mockito.eq("agent-base.events"), Mockito.eq("thread.created"),
                Mockito.eq(false), Mockito.any(AMQP.BasicProperties.class), Mockito.any(byte[].class));
        queue.close();
        Mockito.verify(channel).close();
        Mockito.verify(conn).close();
    }

    @Test
    void publishRejectsUnknownTypeAndOversizePayload() throws Exception {
        Settings.TaskQueueSettings s = defaults();
        TaskQueue queue = new TaskQueue(s);
        assertThrows(TaskQueueError.class, () -> queue.publish("unknown", Map.of(), Map.of()));

        ConnectionFactory factory = Mockito.mock(ConnectionFactory.class);
        Connection conn = Mockito.mock(Connection.class);
        Channel channel = Mockito.mock(Channel.class);
        Mockito.when(factory.newConnection("agent-base-task-queue")).thenReturn(conn);
        Mockito.when(conn.createChannel()).thenReturn(channel);
        Mockito.when(conn.isOpen()).thenReturn(true);
        Mockito.when(channel.isOpen()).thenReturn(true);
        TaskQueue connected = new TaskQueue(s, factory);
        Map<String, Object> huge = new LinkedHashMap<>();
        for (int i = 0; i < 20; i++) {
            huge.put("k" + i, "x".repeat(1024));
        }
        TaskQueueError error = assertThrows(TaskQueueError.class,
                () -> connected.publish("ingest", huge, Map.of()));
        assertTrue(error.getMessage().contains("too large"));
        assertEquals(0, connected.publishedCount());
    }

    @Test
    void publishFailureMarksHealthErrorAndCountsFailure() throws Exception {
        Settings.TaskQueueSettings s = defaults();
        ConnectionFactory factory = Mockito.mock(ConnectionFactory.class);
        Connection conn = Mockito.mock(Connection.class);
        Channel channel = Mockito.mock(Channel.class);
        Mockito.when(factory.newConnection("agent-base-task-queue")).thenReturn(conn);
        Mockito.when(conn.createChannel()).thenReturn(channel);
        Mockito.when(conn.isOpen()).thenReturn(true);
        Mockito.when(channel.isOpen()).thenReturn(true);
        Mockito.doThrow(new IOException("publish boom")).when(channel)
                .basicPublish(Mockito.anyString(), Mockito.anyString(), Mockito.anyBoolean(),
                        Mockito.any(AMQP.BasicProperties.class), Mockito.any(byte[].class));

        TaskQueue queue = new TaskQueue(s, factory);
        assertThrows(TaskQueueError.class, () -> queue.publish("ingest", Map.of(), Map.of()));
        assertEquals(1, queue.failureCount());
        assertEquals("error", queue.health());
        assertNotNull(queue.lastError());
        assertTrue(queue.lastError().contains("publish failed"));

        Mockito.doThrow(new IOException("event boom")).when(channel)
                .basicPublish(Mockito.eq("agent-base.events"), Mockito.anyString(), Mockito.anyBoolean(),
                        Mockito.any(AMQP.BasicProperties.class), Mockito.any(byte[].class));
        assertThrows(TaskQueueError.class, () -> queue.publishEvent("x", Map.of()));
        assertEquals(2, queue.failureCount());
    }

    @Test
    void connectFailureSetsLastErrorAndThrows() throws Exception {
        Settings.TaskQueueSettings s = defaults();
        ConnectionFactory factory = Mockito.mock(ConnectionFactory.class);
        Mockito.when(factory.newConnection("agent-base-task-queue"))
                .thenThrow(new IOException("broker down"));
        TaskQueue queue = new TaskQueue(s, factory);
        TaskQueueError error = assertThrows(TaskQueueError.class, queue::connect);
        assertTrue(error.getMessage().contains("connect failed"));
        assertEquals("error", queue.health());
        assertTrue(queue.lastError().contains("broker down"));
    }

    @Test
    void refreshDepthsAndMetricsRenderQueueGauges() throws Exception {
        Settings.TaskQueueSettings s = defaults();
        ConnectionFactory factory = Mockito.mock(ConnectionFactory.class);
        Connection conn = Mockito.mock(Connection.class);
        Channel channel = Mockito.mock(Channel.class);
        Mockito.when(factory.newConnection("agent-base-task-queue")).thenReturn(conn);
        Mockito.when(conn.createChannel()).thenReturn(channel);
        Mockito.when(conn.isOpen()).thenReturn(true);
        Mockito.when(channel.isOpen()).thenReturn(true);
        AMQP.Queue.DeclareOk ok = Mockito.mock(AMQP.Queue.DeclareOk.class);
        Mockito.when(ok.getMessageCount()).thenReturn(3);
        Mockito.when(ok.getConsumerCount()).thenReturn(1);
        Mockito.when(channel.queueDeclarePassive(Mockito.anyString())).thenReturn(ok);

        TaskQueue queue = new TaskQueue(s, factory);
        Map<String, TaskQueue.Depth> depths = queue.refreshDepths();
        assertEquals(8, depths.size());
        assertEquals(new TaskQueue.Depth(3, 1), depths.get("tasks.ingest"));
        assertEquals(new TaskQueue.Depth(3, 1), depths.get("dlq.ingest"));
        assertEquals(8, queue.depths().size());
        queue.ping();
        String metrics = queue.renderMetrics();
        assertTrue(metrics.contains("task_queue_published_total 0"));
        assertTrue(metrics.contains("task_queue_publish_failures_total 0"));
        assertTrue(metrics.contains("task_queue_consumed_total 0"));
        assertTrue(metrics.contains("task_queue_retried_total 0"));
        assertTrue(metrics.contains("task_queue_dead_lettered_total 0"));
        assertTrue(metrics.contains("rabbitmq_queue_ready{queue=\"tasks.ingest\"} 3"));
        assertTrue(metrics.contains("rabbitmq_queue_consumers{queue=\"tasks.ingest\"} 1"));

        queue.countConsumed();
        queue.countRetried();
        queue.countDeadLettered();
        assertTrue(queue.renderMetrics().contains("task_queue_consumed_total 1"));
        assertTrue(queue.renderMetrics().contains("task_queue_retried_total 1"));
        assertTrue(queue.renderMetrics().contains("task_queue_dead_lettered_total 1"));
    }

    @Test
    void refreshDepthsFailureMarksError() throws Exception {
        Settings.TaskQueueSettings s = defaults();
        ConnectionFactory factory = Mockito.mock(ConnectionFactory.class);
        Connection conn = Mockito.mock(Connection.class);
        Channel channel = Mockito.mock(Channel.class);
        Mockito.when(factory.newConnection("agent-base-task-queue")).thenReturn(conn);
        Mockito.when(conn.createChannel()).thenReturn(channel);
        Mockito.when(conn.isOpen()).thenReturn(true);
        Mockito.when(channel.isOpen()).thenReturn(true);
        Mockito.when(channel.queueDeclarePassive(Mockito.anyString()))
                .thenThrow(new IOException("passive failed"));
        TaskQueue queue = new TaskQueue(s, factory);
        TaskQueueError error = assertThrows(TaskQueueError.class, queue::refreshDepths);
        assertTrue(error.getMessage().contains("depth query failed"));
        assertEquals("error", queue.health());
    }
}
