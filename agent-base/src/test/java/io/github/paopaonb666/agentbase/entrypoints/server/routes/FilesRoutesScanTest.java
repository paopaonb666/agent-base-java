package io.github.paopaonb666.agentbase.entrypoints.server.routes;

import java.lang.reflect.Constructor;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import io.github.paopaonb666.agentbase.core.AgentModule;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends;
import io.github.paopaonb666.agentbase.entrypoints.server.HttpError;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** WP4：上传安全扫描钩子（拒绝 400 且不落库；通过正常入库）。 */
class FilesRoutesScanTest {

    private static final AuthBackends.AuthBackend PASS_THROUGH_AUTH =
            (userId, sig, ts, nonce, settings) ->
                    userId == null || userId.isEmpty() ? "default" : userId;

    @AfterEach
    void clearHook() {
        FilesRoutes.setUploadScanHook(null);
    }

    private static AgentRuntime runtime(Settings settings, Object fileStore) throws Exception {
        Map<String, AgentModule> modules = Map.of("chat", new AgentModule() {
            @Override public String name() { return "chat"; }
            @Override public String description() { return "stub"; }
            @Override public io.github.paopaonb666.agentbase.core.graph.CompiledGraph buildGraph(
                    ModuleContext ctx) {
                throw new UnsupportedOperationException();
            }
            @Override public List<io.github.paopaonb666.agentbase.core.tools.AgentTool> getTools() {
                return List.of();
            }
        });
        Constructor<AgentRuntime> ctor = AgentRuntime.class.getDeclaredConstructor(
                Settings.class, io.github.paopaonb666.agentbase.core.llm.ModelRuntime.class,
                Map.class, io.github.paopaonb666.agentbase.core.tools.ToolPool.class,
                io.github.paopaonb666.agentbase.core.graph.Checkpointer.class,
                io.github.paopaonb666.agentbase.extensions.toollog.ToolCallRecorder.class,
                io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileStore.class,
                AgentModule.MemoryServicePort.class,
                io.github.paopaonb666.agentbase.core.storage.CoreStore.class,
                AgentModule.PlanStorePort.class);
        ctor.setAccessible(true);
        return ctor.newInstance(settings, null, modules, null, null, null, fileStore, null, null, null);
    }

    private static Object recordingStore(List<String> calls) {
        return Proxy.newProxyInstance(
                io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileStore.class
                        .getClassLoader(),
                new Class<?>[]{io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileStore.class},
                (proxy, method, args) -> {
                    calls.add(method.getName());
                    if (method.getReturnType() == int.class) return 0;
                    if (method.getReturnType() == long.class) return 0L;
                    if (method.getReturnType() == boolean.class) return false;
                    return null;
                });
    }

    @Test
    void rejectedUploadReturns400AndDoesNotSave() throws Exception {
        Settings settings = Settings.load(Map.of("ENV", "development"), null);
        List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
        FilesRoutes routes = new FilesRoutes(runtime(settings, recordingStore(calls)), PASS_THROUGH_AUTH);
        AtomicReference<String> seenName = new AtomicReference<>();
        AtomicReference<byte[]> seenData = new AtomicReference<>();
        FilesRoutes.setUploadScanHook((filename, data) -> {
            seenName.set(filename);
            seenData.set(data);
            throw new IllegalStateException("malware");
        });
        HttpError error = assertThrows(HttpError.class, () -> routes.uploadFile("chat",
                new MockMultipartFile("file", "evil.txt", "text/plain",
                        "bad".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                "u1", null, null, null));
        assertEquals(400, error.status());
        assertTrue(error.getMessage().contains("安全扫描"), error.getMessage());
        assertEquals("evil.txt", seenName.get());
        assertEquals("bad", new String(seenData.get(), java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(calls.stream().noneMatch("save"::equals), calls.toString());
    }

    @Test
    void acceptedUploadProceedsToSave() throws Exception {
        Settings settings = Settings.load(Map.of("ENV", "development"), null);
        List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
        FilesRoutes routes = new FilesRoutes(runtime(settings, recordingStore(calls)), PASS_THROUGH_AUTH);
        FilesRoutes.setUploadScanHook((filename, data) -> { });
        Map<String, Object> meta = routes.uploadFile("chat",
                new MockMultipartFile("file", "notes.txt", "text/plain",
                        "hello".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                "u1", null, null, null);
        assertEquals("notes.txt", meta.get("filename"));
        assertTrue(calls.contains("save"), calls.toString());
    }
}
