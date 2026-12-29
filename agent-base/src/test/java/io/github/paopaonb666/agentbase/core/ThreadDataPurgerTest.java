package io.github.paopaonb666.agentbase.core;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.Checkpointer;
import io.github.paopaonb666.agentbase.core.storage.CoreStore;
import io.github.paopaonb666.agentbase.core.storage.MessageNodeRecord;
import io.github.paopaonb666.agentbase.core.storage.tree.TreeService;
import io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileStore;
import io.github.paopaonb666.agentbase.extensions.redissvc.FakeRedisService;
import io.github.paopaonb666.agentbase.extensions.toollog.ToolCallRecorder;
import io.github.paopaonb666.agentbase.toolkit.mcp.McpSources;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.lang.reflect.Constructor;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 线程数据删除唯一收口（对应 Python {@code purge_thread_data}）：树锁内
 * 级联删除、索引行最后删、树锁争用一行不删。
 */
class ThreadDataPurgerTest {

    private static AgentRuntime runtime(Map<String, AgentModule> modules,
                                        Checkpointer checkpointer,
                                        UploadedFileStore fileStore,
                                        AgentModule.MemoryServicePort memory,
                                        CoreStore threadIndex,
                                        io.github.paopaonb666.agentbase.extensions.redissvc.RedisService redis)
            throws Exception {
        Constructor<AgentRuntime> ctor = AgentRuntime.class.getDeclaredConstructor(
                Settings.class, io.github.paopaonb666.agentbase.core.llm.ModelRuntime.class,
                Map.class, io.github.paopaonb666.agentbase.core.tools.ToolPool.class,
                Checkpointer.class, ToolCallRecorder.class, UploadedFileStore.class,
                AgentModule.MemoryServicePort.class, CoreStore.class,
                AgentModule.PlanStorePort.class, McpSources.McpAssembly.class,
                io.github.paopaonb666.agentbase.core.graph.CompactionService.class,
                io.github.paopaonb666.agentbase.extensions.redissvc.RedisService.class);
        ctor.setAccessible(true);
        return ctor.newInstance(Settings.load(Map.of("ENV", "development"), null), null,
                modules, null, checkpointer, null, fileStore, memory, threadIndex, null,
                null, null, redis);
    }

    private static MessageNodeRecord node(String id) {
        return MessageNodeRecord.alive(id, "chat:t1", null, "human", "hi", false,
                null, null, null, null, null, null, false, false, 1.0, 1, "m-" + id);
    }

    @Test
    void purgeDeletesAllStoresAndIndexRowLast() throws Exception {
        Checkpointer checkpointer = mock(Checkpointer.class);
        UploadedFileStore fileStore = mock(UploadedFileStore.class);
        AgentModule.MemoryServicePort memory = mock(AgentModule.MemoryServicePort.class);
        CoreStore index = mock(CoreStore.class);
        when(index.listNodes("chat:t1", false)).thenReturn(List.of(node("n1"), node("n2")));
        Map<String, AgentModule> modules = new LinkedHashMap<>();
        modules.put("chat", mock(AgentModule.class));
        modules.put("planner", mock(AgentModule.class));
        AgentRuntime rt = runtime(modules, checkpointer, fileStore, memory, index, null);

        List<String> ids = ThreadDataPurger.purge(rt, "chat:t1");
        assertEquals(List.of("n1", "n2"), ids);

        InOrder order = inOrder(checkpointer, fileStore, index, memory);
        order.verify(checkpointer).deleteThread("chat:t1");
        order.verify(checkpointer).deleteThread("chat:t1@chat");
        order.verify(checkpointer).deleteThread("chat:t1@planner");
        order.verify(fileStore).deleteForThread("chat:t1");
        order.verify(index).listNodes("chat:t1", false);
        order.verify(index).deleteNodesForThread("chat:t1");
        order.verify(index).deletePlan("chat:t1");
        order.verify(memory).purgeThread("chat:t1", false);
        order.verify(index).deleteThreadIndex("chat:t1");
    }

    @Test
    void purgeWithoutOptionalStoresStillDeletesCheckpointer() throws Exception {
        Checkpointer checkpointer = mock(Checkpointer.class);
        AgentRuntime rt = runtime(Map.of(), checkpointer, null, null, null, null);
        assertEquals(List.of(), ThreadDataPurger.purge(rt, "chat:t1"));
        verify(checkpointer).deleteThread("chat:t1");
    }

    @Test
    void treeBusyDeletesNothing() throws Exception {
        Checkpointer checkpointer = mock(Checkpointer.class);
        UploadedFileStore fileStore = mock(UploadedFileStore.class);
        AgentModule.MemoryServicePort memory = mock(AgentModule.MemoryServicePort.class);
        CoreStore index = mock(CoreStore.class);
        FakeRedisService redis = new FakeRedisService() {
            @Override
            public String acquireLock(String key, long ttlSeconds, double acquireTimeoutSeconds) {
                if (key.startsWith("lock:tree:")) {
                    return null;
                }
                return super.acquireLock(key, ttlSeconds, acquireTimeoutSeconds);
            }
        };
        AgentRuntime rt = runtime(Map.of(), checkpointer, fileStore, memory, index, redis);
        assertThrows(TreeService.TreeBusyError.class,
                () -> ThreadDataPurger.purge(rt, "chat:t1"));
        verify(checkpointer, never()).deleteThread(anyString());
        verify(fileStore, never()).deleteForThread(anyString());
        verify(index, never()).deleteThreadIndex(anyString());
        verify(memory, never()).purgeThread(anyString(), anyBoolean());
    }

    @Test
    void purgeMemoriesFlagIsForwarded() throws Exception {
        Checkpointer checkpointer = mock(Checkpointer.class);
        AgentModule.MemoryServicePort memory = mock(AgentModule.MemoryServicePort.class);
        AgentRuntime rt = runtime(Map.of(), checkpointer, null, memory, null, null);
        ThreadDataPurger.purge(rt, "chat:t1", true);
        verify(memory).purgeThread("chat:t1", true);
    }

    @Test
    void missingCheckpointerIsRejected() throws Exception {
        AgentRuntime rt = runtime(Map.of(), null, null, null, null, null);
        assertThrows(IllegalStateException.class,
                () -> ThreadDataPurger.purge(rt, "chat:t1"));
    }
}
