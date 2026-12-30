package io.github.paopaonb666.agentbase.entrypoints.server.routes;

import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.RunConfig;
import io.github.paopaonb666.agentbase.core.storage.CoreStore;
import io.github.paopaonb666.agentbase.core.storage.MessageNodeRecord;
import io.github.paopaonb666.agentbase.core.storage.ThreadIndexRecord;
import io.github.paopaonb666.agentbase.core.storage.tree.TreeNodes;
import io.github.paopaonb666.agentbase.core.storage.tree.TreeService;
import io.github.paopaonb666.agentbase.entrypoints.server.ErrorCode;
import io.github.paopaonb666.agentbase.entrypoints.server.HttpError;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * /v1/runs 的树准备（v3 §12 P2-11）：先于 create tx 执行，human 节点 id
 * 由 run_id 派生确定性值（重试复用同一节点，不重复落树）；regenerate
 * 复用既有 human 锚点并物化其祖先链；普通轮在父节点下追加 human 并
 * 物化父链。
 */
final class RunTreeTurns {

    private RunTreeTurns() {
    }

    record Prepared(String turnNodeId, String createdNodeId, String previousPointer) {
        static Prepared none() {
            return new Prepared(null, null, null);
        }
    }

    static Prepared prepare(AgentRuntime runtime, String module, String graphModule,
                            String fullThreadId, String userThreadId, String userId,
                            String runId, String rawMessage, String parentNodeId,
                            boolean regenerate, List<Map<String, Object>> attachmentsMeta) {
        return prepare(runtime, module, graphModule, fullThreadId, userThreadId, userId, runId,
                rawMessage, null, parentNodeId, regenerate, attachmentsMeta);
    }

    static Prepared prepare(AgentRuntime runtime, String module, String graphModule,
                            String fullThreadId, String userThreadId, String userId,
                            String runId, String rawMessage,
                            dev.langchain4j.data.message.UserMessage humanMessage,
                            String parentNodeId, boolean regenerate,
                            List<Map<String, Object>> attachmentsMeta) {
        CoreStore treeStore = runtime.threadIndex();
        if (treeStore == null) {
            return Prepared.none();
        }
        String title = regenerate || rawMessage == null || rawMessage.isEmpty()
                ? userThreadId
                : rawMessage.substring(0, Math.min(60, rawMessage.length()));
        CoreStore.ClaimResult claim = CoreStore.claimOrGet(treeStore,
                ThreadIndexRecord.create(fullThreadId, userId, module, title));
        ThreadIndexRecord claimed = claim.entry();
        if (!claimed.userId().equals(userId)) {
            throw new HttpError(404, ErrorCode.NOT_FOUND, "线程不存在：" + userThreadId);
        }
        boolean claimedFresh = claim.created();
        CompiledGraph messageGraph = runtime.graph(module);
        if (messageGraph == null) {
            messageGraph = runtime.graph(graphModule);
        }
        Settings settings = runtime.settings();
        RunConfig config = new RunConfig(fullThreadId, userId,
                settings == null ? 32 : settings.agentRecursionLimit);
        try (TreeService.Lock ignored = TreeService.writeLock(runtime.redis(), fullThreadId)) {
            List<MessageNodeRecord> nodes = new ArrayList<>(messageGraph == null
                    ? nonNull(treeStore.listNodes(fullThreadId, false))
                    : TreeService.ensureThreadTree(treeStore, messageGraph, config, fullThreadId));
            String pointer = treeStore.getCurrentNode(fullThreadId);
            String previousPointer = pointer;
            MessageNodeRecord parentNode = null;
            if (parentNodeId != null && !parentNodeId.isEmpty()) {
                for (MessageNodeRecord node : nodes) {
                    if (node.nodeId().equals(parentNodeId)) {
                        if (node.deletedAt() != null) {
                            throw new HttpError(404, ErrorCode.NOT_FOUND,
                                    "分岔节点不存在：" + parentNodeId);
                        }
                        if (regenerate && !"human".equals(node.role())) {
                            throw new HttpError(400, ErrorCode.BAD_REQUEST,
                                    "重新生成的挂载点必须是用户消息（节点 " + parentNodeId + " 不是）");
                        }
                        parentNode = node;
                        break;
                    }
                }
                if (parentNode == null) {
                    throw new HttpError(404, ErrorCode.NOT_FOUND, "分岔节点不存在：" + parentNodeId);
                }
            } else {
                if (pointer != null) {
                    for (MessageNodeRecord node : nodes) {
                        if (node.nodeId().equals(pointer) && node.deletedAt() == null) {
                            parentNode = node;
                            break;
                        }
                    }
                }
                if (parentNode == null && !nodes.isEmpty()) {
                    parentNode = nodes.get(nodes.size() - 1);
                }
                if (regenerate) {
                    parentNode = nearestHumanAbove(nodes, parentNode);
                    if (parentNode == null) {
                        throw new HttpError(400, ErrorCode.BAD_REQUEST,
                                "会话还没有用户消息，无法重新生成");
                    }
                }
            }
            if (regenerate) {
                treeStore.setCurrentNode(fullThreadId, parentNode.nodeId());
                materializeParent(messageGraph, config, treeStore, fullThreadId, nodes,
                        parentNode.nodeId());
                return new Prepared(parentNode.nodeId(), null, previousPointer);
            }
            String deterministicId = humanNodeId(runId);
            MessageNodeRecord existing = treeStore.getNode(fullThreadId, deterministicId);
            if (existing != null && existing.deletedAt() == null && "human".equals(existing.role())) {
                if (!nodes.contains(existing)) {
                    nodes.add(existing);
                }
                treeStore.setCurrentNode(fullThreadId, existing.nodeId());
                materializeParent(messageGraph, config, treeStore, fullThreadId, nodes,
                        existing.nodeId());
                return new Prepared(existing.nodeId(), null, previousPointer);
            }
            int seq = treeStore.nextNodeSeq(fullThreadId);
            String attachmentsJson = attachmentsMeta == null || attachmentsMeta.isEmpty()
                    ? "[]" : TreeNodes.toJson(attachmentsMeta);
            MessageNodeRecord humanNode = TreeNodes.fromChatMessage(
                    humanMessage == null
                            ? dev.langchain4j.data.message.UserMessage.from(
                                    rawMessage == null ? "" : rawMessage)
                            : humanMessage,
                    fullThreadId, parentNode == null ? null : parentNode.nodeId(), seq,
                    attachmentsJson, deterministicId);
            treeStore.appendNode(humanNode);
            nodes.add(humanNode);
            treeStore.setCurrentNode(fullThreadId, humanNode.nodeId());
            materializeParent(messageGraph, config, treeStore, fullThreadId, nodes,
                    humanNode.nodeId());
            return new Prepared(humanNode.nodeId(), humanNode.nodeId(), previousPointer);
        } catch (TreeService.TreeBusyError e) {
            rollbackFreshClaim(treeStore, claimedFresh, fullThreadId);
            throw new HttpError(503, ErrorCode.THREAD_BUSY, e.getMessage());
        } catch (TreeNodes.TreeError e) {
            rollbackFreshClaim(treeStore, claimedFresh, fullThreadId);
            throw new HttpError(400, ErrorCode.BAD_REQUEST, e.getMessage());
        } catch (RuntimeException e) {
            rollbackFreshClaim(treeStore, claimedFresh, fullThreadId);
            throw e;
        }
    }

    /** create tx 失败时回滚本次树准备（软删新建节点并恢复指针；失败静默）。 */
    static void rollback(AgentRuntime runtime, String fullThreadId, Prepared prepared) {
        if (prepared == null || prepared.turnNodeId() == null || runtime.threadIndex() == null) {
            return;
        }
        try (TreeService.Lock ignored = TreeService.writeLock(runtime.redis(), fullThreadId)) {
            if (prepared.createdNodeId() != null) {
                runtime.threadIndex().setNodesDeleted(fullThreadId,
                        List.of(prepared.createdNodeId()), true);
            }
            runtime.threadIndex().setCurrentNode(fullThreadId, prepared.previousPointer());
        } catch (RuntimeException ignored) {
            // 回滚失败由保留期清理孤儿节点兜底。
        }
    }

    /** 以 run_id 派生确定性 human 节点 id（<=32 字符，message_nodes.node_id 列宽 32）。 */
    static String humanNodeId(String runId) {
        String compact = runId.replace("-", "");
        if (compact.length() <= 32) {
            return compact;
        }
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(runId.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(32);
            for (int i = 0; i < 16; i++) {
                hex.append(Character.forDigit((digest[i] >> 4) & 0xF, 16))
                        .append(Character.forDigit(digest[i] & 0xF, 16));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static void materializeParent(CompiledGraph graph, RunConfig config,
                                          CoreStore treeStore, String fullThreadId,
                                          List<MessageNodeRecord> nodes, String anchorId) {
        if (graph == null) {
            return;
        }
        List<MessageNodeRecord> path = TreeNodes.buildPath(nodes, anchorId);
        List<MessageNodeRecord> parentPath = path.isEmpty()
                ? List.of() : path.subList(0, path.size() - 1);
        TreeService.materializeBranch(treeStore, graph, config, fullThreadId, parentPath);
    }

    private static List<MessageNodeRecord> nonNull(List<MessageNodeRecord> nodes) {
        return nodes == null ? List.of() : nodes;
    }

    private static MessageNodeRecord nearestHumanAbove(List<MessageNodeRecord> nodes,
                                                       MessageNodeRecord from) {
        if (from == null) {
            return null;
        }
        Map<String, MessageNodeRecord> byId = new LinkedHashMap<>();
        for (MessageNodeRecord node : nodes) {
            byId.put(node.nodeId(), node);
        }
        String cursor = from.parentId();
        int guard = nodes.size() + 1;
        while (cursor != null && guard-- > 0) {
            MessageNodeRecord node = byId.get(cursor);
            if (node == null || node.deletedAt() != null) {
                break;
            }
            if ("human".equals(node.role())) {
                return node;
            }
            cursor = node.parentId();
        }
        return "human".equals(from.role()) ? from : null;
    }

    private static void rollbackFreshClaim(CoreStore treeStore, boolean claimedFresh,
                                           String fullThreadId) {
        if (!claimedFresh) {
            return;
        }
        try {
            treeStore.deleteThreadIndex(fullThreadId);
        } catch (RuntimeException ignored) {
            // 回滚自身失败静默——索引行可在下次认领时被刷新自愈。
        }
    }
}
