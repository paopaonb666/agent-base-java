package io.github.paopaonb666.agentbase.extensions.taskqueue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.Envelope;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.storage.CoreStore;
import io.github.paopaonb666.agentbase.core.storage.MemoryCoreStore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** TaskWorker：手动 ack、幂等、超时、重试/DLQ、once 与优雅停机。 */
class TaskWorkerTest {

    private static Settings.TaskQueueSettings settings() {
        Settings.TaskQueueSettings s = new Settings.TaskQueueSettings();
        s.taskTimeoutSeconds = 1.0;
        s.maxAttempts = 3;
        s.retryDelaysSeconds = List.of(10, 60);
        return s;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static void markRunning(TaskWorker worker) throws Exception {
        Field field = TaskWorker.class.getDeclaredField("running");
        field.setAccessible(true);
        ((AtomicBoolean) field.get(worker)).set(true);
    }

    private static void deliver(TaskWorker worker, String queueName, long tag,
                                String messageId, Map<String, Object> headers, String body)
            throws Exception {
        Method method = TaskWorker.class.getDeclaredMethod("handleDelivery", String.class,
                Envelope.class, AMQP.BasicProperties.class, byte[].class);
        method.setAccessible(true);
        AMQP.BasicProperties props = new AMQP.BasicProperties.Builder()
                .messageId(messageId)
                .headers(headers)
                .build();
        method.invoke(worker, queueName, new Envelope(tag, false, "", queueName),
                props, body.getBytes(StandardCharsets.UTF_8));
    }

    private static String body(String taskType, String messageId, Map<String, Object> payload) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"task_type\":\"").append(taskType).append("\",\"message_id\":\"")
                .append(messageId).append("\",\"payload\":{");
        boolean first = true;
        for (Map.Entry<String, Object> e : payload.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(e.getKey()).append("\":\"").append(e.getValue()).append('"');
        }
        sb.append("}}");
        return sb.toString();
    }

    @Test
    void successAcksCompletesIdempotencyAndCountsConsumed() throws Exception {
        Settings.TaskQueueSettings s = settings();
        TaskQueue queue = Mockito.mock(TaskQueue.class);
        MemoryCoreStore store = new MemoryCoreStore();
        AtomicReference<TaskMessage> seen = new AtomicReference<>();
        TaskWorker worker = new TaskWorker(s, queue, store,
                Map.of("ingest", seen::set));
        Channel channel = Mockito.mock(Channel.class);
        setField(worker, "channel", channel);
        markRunning(worker);

        deliver(worker, "tasks.ingest", 7L, "m-1", Map.of("attempt", 0, "trace_id", "t1"),
                body("ingest", "m-1", Map.of("file_id", "f1")));

        assertNotNull(seen.get());
        assertEquals("ingest", seen.get().taskType());
        assertEquals("m-1", seen.get().messageId());
        assertEquals("f1", seen.get().payload().get("file_id"));
        assertEquals(0, seen.get().attempt());
        assertEquals("t1", seen.get().headers().get("trace_id"));
        assertEquals(7L, seen.get().deliveryTag());
        Mockito.verify(channel).basicAck(7L, false);
        Mockito.verify(queue).countConsumed();
        assertEquals("done", store.getTaskIdempotency("m-1").status());
    }

    @Test
    void duplicateMessageIsAckedAndSkipped() throws Exception {
        Settings.TaskQueueSettings s = settings();
        TaskQueue queue = Mockito.mock(TaskQueue.class);
        MemoryCoreStore store = new MemoryCoreStore();
        assertTrue(store.claimTaskIdempotency("dup-1"));
        AtomicInteger calls = new AtomicInteger();
        TaskWorker worker = new TaskWorker(s, queue, store,
                Map.of("ingest", msg -> calls.incrementAndGet()));
        Channel channel = Mockito.mock(Channel.class);
        setField(worker, "channel", channel);
        markRunning(worker);

        deliver(worker, "tasks.ingest", 1L, "dup-1", Map.of(), body("ingest", "dup-1", Map.of()));
        assertEquals(0, calls.get());
        Mockito.verify(channel).basicAck(1L, false);
        Mockito.verify(queue, Mockito.never()).countConsumed();
    }

    @Test
    void failureRetriesWithBackoffThenDeadLetters() throws Exception {
        Settings.TaskQueueSettings s = settings();
        TaskQueue queue = Mockito.mock(TaskQueue.class);
        MemoryCoreStore store = new MemoryCoreStore();
        TaskWorker worker = new TaskWorker(s, queue, store,
                Map.of("ingest", msg -> { throw new IllegalStateException("boom"); }));
        Channel channel = Mockito.mock(Channel.class);
        setField(worker, "channel", channel);
        markRunning(worker);

        String payload = body("ingest", "fail-1", Map.of("file_id", "f1"));
        deliver(worker, "tasks.ingest", 2L, "fail-1", Map.of("attempt", 0), payload);
        Mockito.verify(queue).publishRaw(Mockito.eq(""), Mockito.eq("retry.ingest.10s"),
                Mockito.eq(payload), Mockito.eq("fail-1"), Mockito.argThat(headers ->
                        Integer.valueOf(1).equals(headers.get("attempt"))
                                && "ingest".equals(headers.get("task_type"))
                                && "fail-1".equals(headers.get("message_id"))));
        Mockito.verify(queue).countRetried();
        Mockito.verify(channel).basicAck(2L, false);
        assertNull(store.getTaskIdempotency("fail-1"), "失败释放幂等占位");

        deliver(worker, "tasks.ingest", 3L, "fail-1", Map.of("attempt", 1), payload);
        Mockito.verify(queue).publishRaw(Mockito.eq(""), Mockito.eq("retry.ingest.60s"),
                Mockito.eq(payload), Mockito.eq("fail-1"), Mockito.argThat(headers ->
                        Integer.valueOf(2).equals(headers.get("attempt"))));

        deliver(worker, "tasks.ingest", 4L, "fail-1", Map.of("attempt", "2"), payload);
        Mockito.verify(queue).countDeadLettered();
        Mockito.verify(channel).basicNack(4L, false, false);
        Mockito.verify(queue, Mockito.times(2)).countRetried();
    }

    @Test
    void retryPublishFailureRequeuesOriginalMessage() throws Exception {
        Settings.TaskQueueSettings s = settings();
        TaskQueue queue = Mockito.mock(TaskQueue.class);
        Mockito.doThrow(new TaskQueueError("publish failed")).when(queue)
                .publishRaw(Mockito.anyString(), Mockito.anyString(), Mockito.anyString(),
                        Mockito.anyString(), Mockito.anyMap());
        TaskWorker worker = new TaskWorker(s, queue, new MemoryCoreStore(),
                Map.of("ingest", msg -> { throw new IllegalStateException("boom"); }));
        Channel channel = Mockito.mock(Channel.class);
        setField(worker, "channel", channel);
        markRunning(worker);

        deliver(worker, "tasks.ingest", 5L, "retry-fail", Map.of("attempt", 0),
                body("ingest", "retry-fail", Map.of()));
        Mockito.verify(channel).basicNack(5L, false, true);
    }

    @Test
    void timeoutCancelsHandlerAndRetries() throws Exception {
        Settings.TaskQueueSettings s = settings();
        s.taskTimeoutSeconds = 0.05;
        TaskQueue queue = Mockito.mock(TaskQueue.class);
        TaskWorker worker = new TaskWorker(s, queue, new MemoryCoreStore(),
                Map.of("ingest", msg -> Thread.sleep(5_000)));
        Channel channel = Mockito.mock(Channel.class);
        setField(worker, "channel", channel);
        markRunning(worker);

        deliver(worker, "tasks.ingest", 6L, "timeout-1", Map.of("attempt", 0),
                body("ingest", "timeout-1", Map.of()));
        Mockito.verify(queue).publishRaw(Mockito.eq(""), Mockito.eq("retry.ingest.10s"),
                Mockito.anyString(), Mockito.eq("timeout-1"), Mockito.anyMap());
        Mockito.verify(channel).basicAck(6L, false);
    }

    @Test
    void unknownTaskTypeAndInvalidBodyGoToDlq() throws Exception {
        Settings.TaskQueueSettings s = settings();
        TaskQueue queue = Mockito.mock(TaskQueue.class);
        TaskWorker worker = new TaskWorker(s, queue, new MemoryCoreStore(), Map.of());
        Channel channel = Mockito.mock(Channel.class);
        setField(worker, "channel", channel);
        markRunning(worker);

        deliver(worker, "tasks.ingest", 8L, "unknown-1", Map.of(), body("nope", "unknown-1", Map.of()));
        Mockito.verify(queue).countDeadLettered();
        Mockito.verify(channel).basicNack(8L, false, false);

        deliver(worker, "tasks.ingest", 9L, "bad-1", Map.of(), "not-json");
        Mockito.verify(channel).basicNack(9L, false, false);
    }

    @Test
    void idempotencyStoreFailureStillRunsHandler() throws Exception {
        Settings.TaskQueueSettings s = settings();
        TaskQueue queue = Mockito.mock(TaskQueue.class);
        CoreStore broken = Mockito.mock(CoreStore.class);
        Mockito.when(broken.claimTaskIdempotency(Mockito.anyString()))
                .thenThrow(new IllegalStateException("db down"));
        Mockito.doThrow(new IllegalStateException("db down"))
                .when(broken).completeTaskIdempotency(Mockito.anyString(), Mockito.anyString(), Mockito.anyString());
        AtomicInteger calls = new AtomicInteger();
        TaskWorker worker = new TaskWorker(s, queue, broken,
                Map.of("ingest", msg -> calls.incrementAndGet()));
        Channel channel = Mockito.mock(Channel.class);
        setField(worker, "channel", channel);
        markRunning(worker);

        deliver(worker, "tasks.ingest", 10L, "idem-down", Map.of(), body("ingest", "idem-down", Map.of()));
        assertEquals(1, calls.get(), "幂等存储故障按至少一次语义继续执行");
        Mockito.verify(channel).basicAck(10L, false);
    }

    @Test
    void onceLimitStopsWorkerAfterHandling() throws Exception {
        Settings.TaskQueueSettings s = settings();
        TaskQueue queue = Mockito.mock(TaskQueue.class);
        TaskWorker worker = new TaskWorker(s, queue, new MemoryCoreStore(),
                Map.of("ingest", msg -> { }));
        Channel channel = Mockito.mock(Channel.class);
        Connection connection = Mockito.mock(Connection.class);
        setField(worker, "channel", channel);
        setField(worker, "connection", connection);
        markRunning(worker);
        worker.setOnceLimit(1);

        deliver(worker, "tasks.ingest", 11L, "once-1", Map.of(), body("ingest", "once-1", Map.of()));
        assertFalse(worker.isRunning(), "达到 --once 上限后停止");
        Mockito.verify(channel).basicAck(11L, false);
        Mockito.verify(channel).close();
        Mockito.verify(connection).close();
    }

    @Test
    void stopIsIdempotentAndCancelsConsumers() throws Exception {
        Settings.TaskQueueSettings s = settings();
        TaskQueue queue = Mockito.mock(TaskQueue.class);
        TaskWorker worker = new TaskWorker(s, queue, new MemoryCoreStore(), Map.of());
        Channel channel = Mockito.mock(Channel.class);
        Connection connection = Mockito.mock(Connection.class);
        setField(worker, "channel", channel);
        setField(worker, "connection", connection);
        Field tags = TaskWorker.class.getDeclaredField("consumerTags");
        tags.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<String> tagList = (List<String>) tags.get(worker);
        tagList.add("tag-1");
        markRunning(worker);

        worker.stop();
        assertFalse(worker.isRunning());
        Mockito.verify(channel).basicCancel("tag-1");
        Mockito.verify(channel).close();
        Mockito.verify(connection).close();
        worker.stop();
        worker.close();
        Mockito.verify(channel, Mockito.times(1)).close();
    }

    @Test
    void defaultQueuesFollowConfiguredTaskTypes() throws Exception {
        Settings.TaskQueueSettings s = settings();
        s.taskTypes = List.of("ingest", "retention");
        TaskWorker worker = new TaskWorker(s, Mockito.mock(TaskQueue.class),
                new MemoryCoreStore(), Map.of());
        Field queues = TaskWorker.class.getDeclaredField("queues");
        queues.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<String> names = (List<String>) queues.get(worker);
        assertEquals(List.of("tasks.ingest", "tasks.retention"), names);
    }

    @Test
    void nullChannelDeliveryIsIgnored() throws Exception {
        TaskWorker worker = new TaskWorker(settings(), Mockito.mock(TaskQueue.class),
                new MemoryCoreStore(), Map.of());
        deliver(worker, "tasks.ingest", 1L, "m", Map.of(), body("ingest", "m", Map.of()));
        assertFalse(worker.isRunning());
    }
}
