package io.github.paopaonb666.agentbase.entrypoints.server.routes;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.context.ContextEngine;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.RunConfig;
import io.github.paopaonb666.agentbase.core.run.RunInput;
import io.github.paopaonb666.agentbase.core.run.RunRecord;
import io.github.paopaonb666.agentbase.core.storage.CoreStore;
import io.github.paopaonb666.agentbase.core.storage.MessageNodeRecord;
import io.github.paopaonb666.agentbase.core.storage.tree.TreeNodes;
import io.github.paopaonb666.agentbase.core.storage.tree.TreeService;
import io.github.paopaonb666.agentbase.entrypoints.server.Attachments;
import io.github.paopaonb666.agentbase.entrypoints.server.ErrorCode;
import io.github.paopaonb666.agentbase.entrypoints.server.HttpError;
import io.github.paopaonb666.agentbase.entrypoints.server.MessageSerializers;
import io.github.paopaonb666.agentbase.core.prompt.PromptComposer;
import io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileInfo;
import io.github.paopaonb666.agentbase.extensions.filestore.UploadedFileStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * /v1/runs 执行期输入物化：按 run.turnNodeId 物化父分支 → 重建附件注入段
 * 与多模态 human → 合并 attachments extras（绝对消息下标），供 RunExecutor
 * 的 input.apply 使用。与 invoke 的 messagesInput/extra 口径一致。
 */
public final class RunInputs {

    private static final Logger LOG = LoggerFactory.getLogger(RunInputs.class);

    private RunInputs() {
    }

    /** 校验附件属主并取全量信息；缺失/越权同文案 400，存储未启用 503。 */
    public static List<UploadedFileInfo> loadAttachments(AgentRuntime runtime, String userId,
                                                         List<String> fileIds) {
        if (fileIds == null || fileIds.isEmpty()) {
            return List.of();
        }
        UploadedFileStore fileStore = runtime.fileStore();
        if (fileStore == null) {
            throw new HttpError(503, ErrorCode.STORAGE_UNAVAILABLE, "附件存储未启用（存储后端不可用）");
        }
        List<UploadedFileInfo> infos = UploadedFileStore.getMany(fileStore, fileIds,
                UploadedFileStore.Mode.FULL);
        List<String> missingOrUnauthorized = new ArrayList<>();
        for (String fileId : fileIds) {
            boolean exists = infos.stream().anyMatch(i -> i.fileId().equals(fileId));
            boolean owned = infos.stream().anyMatch(i -> i.fileId().equals(fileId)
                    && (i.userId().isEmpty() || i.userId().equals(userId)));
            if (!exists || !owned) {
                missingOrUnauthorized.add(fileId);
            }
        }
        if (!missingOrUnauthorized.isEmpty()) {
            List<String> sorted = new ArrayList<>(missingOrUnauthorized);
            java.util.Collections.sort(sorted);
            throw new HttpError(400, ErrorCode.BAD_REQUEST,
                    "附件不存在或无权访问：" + String.join("，", sorted) + "；请重新上传");
        }
        return infos;
    }

    public static List<Map<String, Object>> attachmentMeta(List<UploadedFileInfo> infos) {
        List<Map<String, Object>> meta = new ArrayList<>();
        for (UploadedFileInfo info : infos) {
            meta.add(Attachments.metaOf(info.fileId(), info.filename(), info.format(),
                    info.pages(), info.truncated(), info.textLen(), info.warning()));
        }
        return meta;
    }

    /** 执行期物化：树分支 + 附件 + regenerate 锚点 → 可 apply 的输入状态。 */
    public static GraphState build(AgentRuntime runtime, RunRecord run, RunInput input) {
        Settings settings = runtime.settings();
        int recursionLimit = settings == null ? 32 : settings.agentRecursionLimit;
        RunConfig config = new RunConfig(run.threadId(), run.userId(), recursionLimit, null,
                run.tenantId(), run.parentRunId(), run.rootRunId(), run.agentId(),
                java.util.Set.of(), 0L);
        CompiledGraph graph = runtime.graph(run.graphModule());
        if (graph == null) {
            graph = runtime.graph(run.module());
        }
        List<ChatMessage> inputMessages = new ArrayList<>();
        CoreStore treeStore = runtime.threadIndex();
        MessageNodeRecord anchor = null;
        if (treeStore != null && run.turnNodeId() != null) {
            anchor = treeStore.getNode(run.threadId(), run.turnNodeId());
            if (anchor != null && anchor.deletedAt() == null && graph != null) {
                try {
                    List<MessageNodeRecord> nodes = treeStore.listNodes(run.threadId(), false);
                    List<MessageNodeRecord> path = TreeNodes.buildPath(nodes, anchor.nodeId());
                    List<MessageNodeRecord> parentPath = path.isEmpty()
                            ? List.of() : path.subList(0, path.size() - 1);
                    try (TreeService.Lock ignored =
                                 TreeService.writeLock(runtime.redis(), run.threadId())) {
                        TreeService.materializeBranch(treeStore, graph, config, run.threadId(),
                                parentPath);
                    }
                } catch (RuntimeException e) {
                    LOG.warn("runs: 物化父分支失败（按已有快照继续）run={}：{}",
                            run.runId(), e.toString());
                }
            }
        }
        GraphState existing = graph == null ? null : graph.getState(config);
        int base = existing == null ? 0 : existing.messages().size();
        Map<String, Object> attachmentsByIndex = new LinkedHashMap<>();
        if (existing != null && existing.extra().get("attachments") instanceof Map<?, ?> prior) {
            for (Map.Entry<?, ?> e : prior.entrySet()) {
                attachmentsByIndex.put(String.valueOf(e.getKey()), e.getValue());
            }
        }
        if (input.regenerate()) {
            if (anchor != null && anchor.deletedAt() == null) {
                ChatMessage anchorMessage = TreeNodes.toChatMessage(anchor);
                if (anchorMessage != null) {
                    inputMessages.add(anchorMessage);
                }
            }
        } else if (!input.attachments().isEmpty()) {
            List<UploadedFileInfo> infos;
            try {
                infos = loadAttachments(runtime, run.userId(), input.attachments());
            } catch (RuntimeException e) {
                LOG.warn("runs: 执行期附件解析失败（按纯文本继续）run={}：{}",
                        run.runId(), e.toString());
                infos = List.of();
            }
            if (!infos.isEmpty()) {
                List<String> blocks = AgentsRoutes.attachmentBlocks(infos);
                if (!blocks.isEmpty()) {
                    String attachmentBlock = ContextEngine.ATTACHMENT_CONTEXT_PREFIX
                            + "，供回答时参考：\n\n" + String.join("\n\n", blocks);
                    PromptComposer.logLayer(PromptComposer.Layer.inputAttachment(attachmentBlock),
                            run.module());
                    inputMessages.add(SystemMessage.from(attachmentBlock));
                }
                List<Map<String, Object>> imageParts = new ArrayList<>();
                for (UploadedFileInfo info : infos) {
                    if (MessageSerializers.IMAGE_STORED_FORMATS.contains(info.format())) {
                        Map<String, Object> meta = new LinkedHashMap<>();
                        meta.put("content", info.content());
                        meta.put("format", info.format());
                        imageParts.add(meta);
                    }
                }
                inputMessages.add(Attachments.humanMessage(input.message(), imageParts));
                attachmentsByIndex.put(String.valueOf(base + inputMessages.size() - 1),
                        attachmentMeta(infos));
                UploadedFileStore fileStore = runtime.fileStore();
                if (fileStore != null) {
                    try {
                        fileStore.bindThread(input.attachments(), run.threadId());
                    } catch (RuntimeException e) {
                        LOG.debug("runs: 附件绑定线程失败（忽略）run={}：{}", run.runId(), e.toString());
                    }
                }
            } else {
                inputMessages.add(UserMessage.from(input.message()));
            }
        } else if (!input.message().isBlank()) {
            inputMessages.add(UserMessage.from(input.message()));
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        if (!attachmentsByIndex.isEmpty()) {
            extra.put("attachments", attachmentsByIndex);
        }
        return new GraphState(inputMessages, extra);
    }
}
