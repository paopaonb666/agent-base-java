package io.github.paopaonb666.agentbase.entrypoints.server.routes;

import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.storage.MemoryCoreStore;
import io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends;
import io.github.paopaonb666.agentbase.entrypoints.server.HttpError;
import io.github.paopaonb666.agentbase.extensions.Metrics;
import io.github.paopaonb666.agentbase.extensions.taskqueue.TaskQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** WP4 条目 117：/v1/ops/status 只读运维状态与鉴权。 */
class SystemRoutesOpsStatusTest {

    private static AgentRuntime runtime(Settings settings, MemoryCoreStore store,
                                        TaskQueue taskQueue) throws Exception {
        Constructor<AgentRuntime> ctor = AgentRuntime.class.getDeclaredConstructor(
                Settings.class, io.github.paopaonb666.agentbase.core.llm.ModelRuntime.class,
                Map.class, io.github.paopaonb666.agentbase.core.tools.ToolPool.class,
                io.github.paopaonb666.agentbase.core.graph.Checkpointer.class,
                io.github.paopaonb666.agentbase.extensions.toollog.ToolCallRecorder.class,
                io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileStore.class,
                AgentModule.MemoryServicePort.class,
                io.github.paopaonb666.agentbase.core.storage.CoreStore.class,
                AgentModule.PlanStorePort.class,
                io.github.paopaonb666.agentbase.toolkit.mcp.McpSources.McpAssembly.class,
                io.github.paopaonb666.agentbase.core.graph.CompactionService.class,
                io.github.paopaonb666.agentbase.extensions.redissvc.RedisService.class,
                io.github.paopaonb666.agentbase.extensions.logqueue.LogQueueForwarder.class,
                TaskQueue.class);
        ctor.setAccessible(true);
        return ctor.newInstance(settings, null, Map.of(), null, null, null, null, null,
                store, null, null, null, null, null, taskQueue);
    }

    private static String sign(String secret, String message) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        StringBuilder sb = new StringBuilder();
        for (byte b : mac.doFinal(message.getBytes(StandardCharsets.UTF_8))) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    @Test
    @SuppressWarnings("unchecked")
    void reportsQueueOutboxCacheAndLocks() throws Exception {
        MemoryCoreStore store = new MemoryCoreStore();
        store.insertOutboxEvent(new io.github.paopaonb666.agentbase.core.storage.CoreStore.OutboxEvent(
                "e1", "thread.created", "{}", "pending", 0, 100.0, null));
        TaskQueue queue = Mockito.mock(TaskQueue.class);
        Mockito.when(queue.refreshDepths()).thenReturn(Map.of(
                "agent-base.tasks.ingest", new TaskQueue.Depth(2, 1)));
        Settings settings = Settings.load(Map.of("ENV", "development"), null);
        SystemRoutes routes = new SystemRoutes(runtime(settings, store, queue),
                new AuthBackends.HmacHeaderAuth());

        Metrics.cache().hit("embedding");
        Metrics.locks().observeWait("run", 0.25);
        Map<String, Object> body = routes.opsStatus(null, null, null, null);
        assertEquals("ok", body.get("status"));
        assertEquals("default", body.get("user_id"));
        Map<String, Object> queues = (Map<String, Object>) body.get("queues");
        assertEquals(true, queues.get("enabled"));
        Map<String, Object> depths = (Map<String, Object>) queues.get("depths");
        Map<String, Object> ingest = (Map<String, Object>) depths.get("agent-base.tasks.ingest");
        assertEquals(2, ingest.get("ready"));
        assertEquals(1, ingest.get("consumers"));
        Map<String, Object> outbox = (Map<String, Object>) body.get("outbox");
        assertEquals(1L, outbox.get("pending"));
        Map<String, Object> cache = (Map<String, Object>) body.get("cache");
        assertTrue(cache.containsKey("embedding"));
        Map<String, Object> locks = (Map<String, Object>) body.get("locks");
        assertTrue(locks.containsKey("waits"));
        assertTrue(locks.containsKey("holds"));
        assertTrue(locks.containsKey("timeouts"));
        assertEquals(Map.of("enabled", false), body.get("redis"));
        assertEquals(Map.of("enabled", true), body.get("task_queue"));
        assertEquals("unsigned-dev", body.get("identity_mode"));
    }

    @Test
    void requiresAuthWhenSecretConfigured() throws Exception {
        Settings settings = Settings.load(Map.of(
                "ENV", "development",
                "MEMORY_AUTH_SECRET", "secret",
                "MEMORY_AUTH_REPLAY_WINDOW_SECONDS", "0"), null);
        SystemRoutes routes = new SystemRoutes(runtime(settings, new MemoryCoreStore(), null),
                new AuthBackends.HmacHeaderAuth());
        HttpError denied = assertThrows(HttpError.class,
                () -> routes.opsStatus(null, null, null, null));
        assertEquals(401, denied.status());
        Map<String, Object> ok = routes.opsStatus("alice", sign("secret", "alice"), null, null);
        assertEquals("alice", ok.get("user_id"));
        assertEquals("hmac-signed", ok.get("identity_mode"));
        assertNotNull(ok.get("cache"));
        assertTrue(AuthBackends.unsignedDevIdentity(
                Settings.load(Map.of("ENV", "development"), null)));
        assertTrue(AuthBackends.unsignedDevBanner().contains("identity_mode=unsigned-dev"));
    }
}
