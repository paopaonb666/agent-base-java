package io.github.paopaonb666.agentbase.extensions.filestore;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import io.github.paopaonb666.agentbase.core.config.Settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

/** WP2 条目 16：附件列裁剪模式与 ModeAware 分派/回退。 */
class UploadedFileStoreModeTest {

    @Test
    void modeAwareStoreReceivesRequestedMode() {
        AtomicReference<UploadedFileStore.Mode> seen = new AtomicReference<>();
        UploadedFileInfo info = new UploadedFileInfo("f1", "", "chat", "u1", "a.txt", "txt",
                null, null, false, 1, "", "text", new byte[0]);
        UploadedFileStore store = new UploadedFileStore() {
            @Override public void save(UploadedFileInfo info) { }
            @Override public List<UploadedFileInfo> getMany(List<String> fileIds) {
                throw new AssertionError("ModeAware 不应回退旧方法");
            }
            @Override public List<UploadedFileInfo> listForUser(String userId, String module, int limit) {
                return List.of();
            }
            @Override public void bindThread(List<String> fileIds, String threadId) { }
            @Override public void deleteForThread(String threadId) { }
            @Override public boolean deleteFile(String fileId) { return false; }
            @Override public int purgeOrphans(int maxAgeHours) { return 0; }
        };
        UploadedFileStore.ModeAware aware = new UploadedFileStore.ModeAware() {
            @Override public List<UploadedFileInfo> getMany(List<String> fileIds, UploadedFileStore.Mode mode) {
                seen.set(mode);
                return List.of(info);
            }
        };
        // 组合一个同时实现两个接口的替身。
        Object combined = java.lang.reflect.Proxy.newProxyInstance(
                UploadedFileStore.class.getClassLoader(),
                new Class<?>[]{UploadedFileStore.class, UploadedFileStore.ModeAware.class},
                (proxy, method, args) -> {
                    if ("getMany".equals(method.getName()) && args.length == 2) {
                        return aware.getMany((List<String>) args[0], (UploadedFileStore.Mode) args[1]);
                    }
                    if ("getMany".equals(method.getName())) {
                        throw new AssertionError("不应回退旧方法");
                    }
                    if (method.getReturnType() == boolean.class) return false;
                    if (method.getReturnType() == int.class) return 0;
                    return null;
                });
        List<UploadedFileInfo> rows = UploadedFileStore.getMany((UploadedFileStore) combined,
                List.of("f1"), UploadedFileStore.Mode.META);
        assertEquals(UploadedFileStore.Mode.META, seen.get());
        assertEquals(1, rows.size());
    }

    @Test
    void nonModeAwareStoreFallsBackToLegacyGetMany() {
        UploadedFileStore store = Mockito.mock(UploadedFileStore.class);
        UploadedFileInfo info = new UploadedFileInfo("f1", "", "chat", "u1", "a.txt", "txt",
                null, null, false, 1, "", "text", new byte[0]);
        Mockito.when(store.getMany(List.of("f1"))).thenReturn(List.of(info));
        assertEquals(List.of(info), UploadedFileStore.getMany(store, List.of("f1"),
                UploadedFileStore.Mode.TEXT));
    }

    @Test
    void factoryBuildsMemoryStoreAndRejectsUnknownBackend() {
        Settings memory = new Settings();
        memory.checkpointer.backend = "memory";
        assertInstanceOf(UploadedFileStores.MemoryUploadedFileStore.class,
                UploadedFileStores.build(memory));
        Settings unknown = new Settings();
        unknown.checkpointer.backend = "sqlite";
        assertNull(UploadedFileStores.build(unknown));
    }
}
