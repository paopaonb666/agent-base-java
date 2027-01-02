package io.github.paopaonb666.agentbase.core.run;

import dev.langchain4j.data.message.ChatMessage;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.RunConfig;
import io.github.paopaonb666.agentbase.core.storage.tree.TreeService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * Run Finalizer 的树尾回写接线：从执行图快照取最终消息，按 run.turnNodeId
 * 锚点幂等追加 AI/tool 尾巴（ADR-013 / W2 Finalizer 语义）。
 */
public final class RunTreeTails {

    private static final Logger LOG = LoggerFactory.getLogger(RunTreeTails.class);

    private RunTreeTails() {
    }

    public static RunFinalizer.TreeTailWriter writer(AgentRuntime runtime, Settings settings) {
        if (runtime == null) {
            return null;
        }
        int recursionLimit = settings == null ? 32 : settings.agentRecursionLimit;
        return run -> {
            if (runtime.threadIndex() == null) {
                return;
            }
            CompiledGraph graph = runtime.graph(run.graphModule());
            if (graph == null) {
                graph = runtime.graph(run.module());
            }
            List<ChatMessage> messages = List.of();
            if (graph != null) {
                GraphState state = graph.getState(
                        new RunConfig(run.threadId(), run.userId(), recursionLimit, null,
                                run.tenantId(), run.parentRunId(), run.rootRunId(), run.agentId(),
                                java.util.Set.of(), 0L));
                if (state != null) {
                    messages = state.messages();
                }
            }
            try (TreeService.Lock ignored =
                         TreeService.writeLock(runtime.redis(), run.threadId())) {
                TreeService.appendTurnTail(runtime.threadIndex(), run.threadId(), messages,
                        run.turnNodeId());
            } catch (RuntimeException e) {
                LOG.warn("finalizer: 树尾回写失败（自弃，下轮物化自愈）run={}：{}",
                        run.runId(), e.toString());
            }
        };
    }
}
