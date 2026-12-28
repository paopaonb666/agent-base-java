package io.github.paopaonb666.agentbase.entrypoints.server.routes;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import dev.langchain4j.data.message.ChatMessage;

import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.RunConfig;
import io.github.paopaonb666.agentbase.core.storage.CoreStore;
import io.github.paopaonb666.agentbase.core.storage.MessageNodeRecord;
import io.github.paopaonb666.agentbase.core.storage.tree.TreeNodes;
import io.github.paopaonb666.agentbase.core.storage.tree.TreeService;
import io.github.paopaonb666.agentbase.entrypoints.server.ErrorCode;
import io.github.paopaonb666.agentbase.entrypoints.server.HttpError;

/**
 * 会话消息树路由（ADR-013 Java 对等移植，对应 Python {@code
 * entrypoints/server/routes/tree.py}）：整树读取、节点维护（重命名/星标/
 * 归档）、子树软删/恢复、活跃分支切换、Markdown/JSON 导出。
 *
 * <p>契约面逐字段对齐 Python（前端与 {@code e2e_tree_check.py} 无感）：
 * role 用前端命名（human/<b>assistant</b>/tool——树 API 与历史接口一致，
 * 存储侧仍是 ai）；全部端点属主校验 404 掩蔽 + 树写操作持会话树写锁
 * （{@code TreeBusyError} → 503）+ 锁内首访迁移（双根链防护，审查 P1-2
 * 的修复纪律）。导出的 Markdown 渲染主线 + 旁支章节（「## 主线」/
 * 「## 分支「…」」标题形态逐字节一致）。
 */
@RestController
@RequestMapping("/v1/agents")
public class TreeRoutes {

    private final AgentRuntime runtime;
    private final io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends.AuthBackend auth;

    public TreeRoutes(AgentRuntime runtime,
            io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends.AuthBackend auth) {
        this.runtime = runtime;
        this.auth = auth;
    }

    // ── 请求体 ──────────────────────────────────────────────────────

    /** 节点维护请求（label 为 null 不修改；空串显式 400——Python 同契约）。 */
    public record NodePatchRequest(String label, Boolean starred, Boolean archived) {
    }

    /** 分支切换请求。 */
    public record JumpRequest(String node_id) {
    }

    // ── 校验辅助 ────────────────────────────────────────────────────

    private String user(String userIdHeader, String sigHeader, String tsHeader,
                        String nonceHeader) {
        return auth.authenticate(userIdHeader, sigHeader, tsHeader, nonceHeader,
                runtime.settings());
    }

    private void validateThreadId(String threadId) {
        if (threadId.length() > 128 || !threadId.matches("(?U)^[\\w.-]+$")) {
            throw new HttpError(422, ErrorCode.VALIDATION,
                    "thread_id 格式非法（[\\w.-]{1,128}）");
        }
    }

    private void validateNodeId(String nodeId) {
        if (nodeId == null || nodeId.length() > 32) {
            throw new HttpError(422, ErrorCode.VALIDATION, "node_id 格式非法（≤32 字符）");
        }
    }

    private void knownModuleOr404(String module) {
        try {
            runtime.graph(module);
        } catch (RuntimeException e) {
            throw new HttpError(404, ErrorCode.NOT_FOUND, "unknown module '" + module + "'");
        }
    }

    private void threadOwnerOr404(String module, String threadId, String userId) {
        var index = runtime.threadIndex();
        if (index == null) {
            return; // 存储降级形态：与 AgentsRoutes 的 requireIndexForDegradedPath 同口径
        }
        var entry = index.getThreadIndex(
                io.github.paopaonb666.agentbase.core.storage.tree.TreeService
                        .fullThreadId(module, threadId));
        if (entry == null || !entry.userId().equals(userId)) {
            throw new HttpError(404, ErrorCode.NOT_FOUND, "线程不存在：" + threadId);
        }
    }

    private CoreStore storeOr503() {
        CoreStore store = runtime.threadIndex();
        if (store == null) {
            throw new HttpError(503, ErrorCode.STORAGE_UNAVAILABLE,
                    "会话树存储不可用（存储后端未装配）");
        }
        return store;
    }

    private RunConfig config(String fullThreadId, String userId) {
        return new RunConfig(fullThreadId, userId, runtime.settings().agentRecursionLimit);
    }

    // ── GET /{module}/threads/{thread_id}/tree ────────────────────────

    @GetMapping("/{module}/threads/{thread_id}/tree")
    public Map<String, Object> getThreadTree(@PathVariable("module") String module,
                                             @PathVariable("thread_id") String threadId,
                                             @RequestParam(value = "with_content",
                                                     required = false, defaultValue = "false")
                                             boolean withContent,
                                             @RequestHeader(value = "X-User-Id", required = false)
                                             String userIdHeader,
                                             @RequestHeader(value = "X-User-Sig", required = false)
                                             String sigHeader,
                                             @RequestHeader(value = "X-User-Timestamp", required = false)
                                             String tsHeader,
                                             @RequestHeader(value = "X-User-Nonce", required = false)
                                             String nonceHeader) {
        String userId = user(userIdHeader, sigHeader, tsHeader, nonceHeader);
        validateThreadId(threadId);
        knownModuleOr404(module);
        CoreStore store = storeOr503();
        threadOwnerOr404(module, threadId, userId);
        String fullThreadId = TreeService.fullThreadId(module, threadId);
        CompiledGraph graph = runtime.graph(module);
        RunConfig config = config(fullThreadId, userId);
        List<MessageNodeRecord> nodes;
        try (TreeService.Lock ignored = TreeService.writeLock(runtime.redis(), fullThreadId)) {
            // 迁移是写操作：与 invoke/维护端点共用同一把树锁（并发首访
            // 双重迁移会产生双根链）。
            nodes = TreeService.ensureThreadTree(store, graph, config, fullThreadId);
        } catch (TreeService.TreeBusyError e) {
            throw new HttpError(503, ErrorCode.THREAD_BUSY, e.getMessage());
        }
        nodes = store.listNodes(fullThreadId, true); // 含软删（前端"已删除"分组/恢复入口）
        String pointer = store.getCurrentNode(fullThreadId);
        List<Map<String, Object>> serialized = new ArrayList<>();
        for (MessageNodeRecord node : nodes) {
            serialized.add(serializeNode(node, withContent));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("thread_id", threadId);
        out.put("module", module);
        out.put("current_node_id", pointer);
        out.put("nodes", serialized);
        return out;
    }

    // ── PATCH /{module}/threads/{thread_id}/nodes/{node_id} ──────────

    @org.springframework.web.bind.annotation.PatchMapping(
            "/{module}/threads/{thread_id}/nodes/{node_id}")
    public Map<String, Object> patchNode(@PathVariable("module") String module,
                                         @PathVariable("thread_id") String threadId,
                                         @PathVariable("node_id") String nodeId,
                                         @RequestBody NodePatchRequest body,
                                         @RequestHeader(value = "X-User-Id", required = false)
                                         String userIdHeader,
                                         @RequestHeader(value = "X-User-Sig", required = false)
                                         String sigHeader,
                                         @RequestHeader(value = "X-User-Timestamp", required = false)
                                         String tsHeader,
                                         @RequestHeader(value = "X-User-Nonce", required = false)
                                         String nonceHeader) {
        String userId = user(userIdHeader, sigHeader, tsHeader, nonceHeader);
        validateThreadId(threadId);
        validateNodeId(nodeId);
        knownModuleOr404(module);
        CoreStore store = storeOr503();
        threadOwnerOr404(module, threadId, userId);
        String fullThreadId = TreeService.fullThreadId(module, threadId);
        if (body == null || (body.label() != null && body.label().isEmpty())) {
            throw new HttpError(400, ErrorCode.BAD_REQUEST,
                    "标签不能为空串（不修改请省略该字段）");
        }
        boolean updated;
        try (TreeService.Lock ignored = TreeService.writeLock(runtime.redis(), fullThreadId)) {
            updated = store.updateNodeMeta(fullThreadId, nodeId, body.label(),
                    body.starred(), body.archived());
        } catch (TreeService.TreeBusyError e) {
            throw new HttpError(503, ErrorCode.THREAD_BUSY, e.getMessage());
        }
        if (!updated) {
            throw new HttpError(404, ErrorCode.NOT_FOUND, "节点不存在：" + nodeId);
        }
        MessageNodeRecord node = store.getNode(fullThreadId, nodeId);
        if (node == null) {
            throw new HttpError(404, ErrorCode.NOT_FOUND, "节点不存在：" + nodeId);
        }
        return Map.of("node", serializeNode(node, true));
    }

    // ── DELETE /{module}/threads/{thread_id}/nodes/{node_id} ─────────

    @DeleteMapping("/{module}/threads/{thread_id}/nodes/{node_id}")
    public Map<String, Object> deleteSubtree(@PathVariable("module") String module,
                                             @PathVariable("thread_id") String threadId,
                                             @PathVariable("node_id") String nodeId,
                                             @RequestParam(value = "cascade", required = false,
                                                     defaultValue = "false") boolean cascade,
                                             @RequestHeader(value = "X-User-Id", required = false)
                                             String userIdHeader,
                                             @RequestHeader(value = "X-User-Sig", required = false)
                                             String sigHeader,
                                             @RequestHeader(value = "X-User-Timestamp", required = false)
                                             String tsHeader,
                                             @RequestHeader(value = "X-User-Nonce", required = false)
                                             String nonceHeader) {
        String userId = user(userIdHeader, sigHeader, tsHeader, nonceHeader);
        validateThreadId(threadId);
        validateNodeId(nodeId);
        knownModuleOr404(module);
        CoreStore store = storeOr503();
        threadOwnerOr404(module, threadId, userId);
        String fullThreadId = TreeService.fullThreadId(module, threadId);
        CompiledGraph graph = runtime.graph(module);
        RunConfig config = config(fullThreadId, userId);
        int changed;
        boolean rolledBack;
        try (TreeService.Lock ignored = TreeService.writeLock(runtime.redis(), fullThreadId)) {
            TreeService.ensureThreadTree(store, graph, config, fullThreadId);
            List<MessageNodeRecord> nodes = store.listNodes(fullThreadId, false);
            MessageNodeRecord target = null;
            for (MessageNodeRecord node : nodes) {
                if (node.nodeId().equals(nodeId)) {
                    target = node;
                    break;
                }
            }
            if (target == null) {
                throw new HttpError(404, ErrorCode.NOT_FOUND, "节点不存在：" + nodeId);
            }
            if (target.parentId() == null) {
                throw new HttpError(400, ErrorCode.BAD_REQUEST,
                        "根节点不可删除（删除整个会话请用 DELETE /threads/{thread_id}）");
            }
            Set<String> subtree = subtreeIds(nodes, nodeId);
            if (subtree.size() > 1 && !cascade) {
                throw new HttpError(409, ErrorCode.VALIDATION,
                        ("该节点下有 %d 个后代；确认删除请带 ?cascade=true")
                                .formatted(subtree.size() - 1));
            }
            changed = store.setNodesDeleted(fullThreadId, new ArrayList<>(subtree), true);
            // 活跃路径被删 → 指针回退到最近的存活祖先。
            String pointer = store.getCurrentNode(fullThreadId);
            rolledBack = false;
            if (pointer != null && subtree.contains(pointer)) {
                List<MessageNodeRecord> path = safePath(nodes, pointer);
                String fallback = null;
                for (int i = path.size() - 2; i >= 0; i--) {
                    if (!subtree.contains(path.get(i).nodeId())) {
                        fallback = path.get(i).nodeId();
                        break;
                    }
                }
                store.setCurrentNode(fullThreadId, fallback);
                rolledBack = true;
            }
        } catch (TreeService.TreeBusyError e) {
            throw new HttpError(503, ErrorCode.THREAD_BUSY, e.getMessage());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", changed);
        out.put("pointer_rolled_back", rolledBack);
        return out;
    }

    // ── POST /{module}/threads/{thread_id}/nodes/{node_id}/restore ───

    @PostMapping("/{module}/threads/{thread_id}/nodes/{node_id}/restore")
    public Map<String, Object> restoreSubtree(@PathVariable("module") String module,
                                              @PathVariable("thread_id") String threadId,
                                              @PathVariable("node_id") String nodeId,
                                              @RequestHeader(value = "X-User-Id", required = false)
                                              String userIdHeader,
                                              @RequestHeader(value = "X-User-Sig", required = false)
                                              String sigHeader,
                                              @RequestHeader(value = "X-User-Timestamp", required = false)
                                              String tsHeader,
                                              @RequestHeader(value = "X-User-Nonce", required = false)
                                              String nonceHeader) {
        String userId = user(userIdHeader, sigHeader, tsHeader, nonceHeader);
        validateThreadId(threadId);
        validateNodeId(nodeId);
        knownModuleOr404(module);
        CoreStore store = storeOr503();
        threadOwnerOr404(module, threadId, userId);
        String fullThreadId = TreeService.fullThreadId(module, threadId);
        int changed;
        try (TreeService.Lock ignored = TreeService.writeLock(runtime.redis(), fullThreadId)) {
            List<MessageNodeRecord> every = store.listNodes(fullThreadId, true);
            MessageNodeRecord target = null;
            for (MessageNodeRecord node : every) {
                if (node.nodeId().equals(nodeId)) {
                    target = node;
                    break;
                }
            }
            if (target == null) {
                throw new HttpError(404, ErrorCode.NOT_FOUND, "节点不存在：" + nodeId);
            }
            Set<String> subtree = subtreeIds(every, nodeId);
            // T2 半活树守卫：父链上仍处于删除态的祖先一并恢复——只恢复
            // 内层会留下"父已删、子存活"的半活树，jump/历史/invoke 全 500。
            Map<String, MessageNodeRecord> byId = new java.util.HashMap<>();
            for (MessageNodeRecord node : every) {
                byId.put(node.nodeId(), node);
            }
            String cursor = target.parentId();
            while (cursor != null) {
                MessageNodeRecord ancestor = byId.get(cursor);
                if (ancestor == null) {
                    break;
                }
                if (ancestor.deletedAt() != null) {
                    subtree.addAll(subtreeIds(every, ancestor.nodeId()));
                }
                cursor = ancestor.parentId();
            }
            changed = store.setNodesDeleted(fullThreadId, new ArrayList<>(subtree), false);
        } catch (TreeService.TreeBusyError e) {
            throw new HttpError(503, ErrorCode.THREAD_BUSY, e.getMessage());
        }
        return Map.of("restored", changed);
    }

    // ── POST /{module}/threads/{thread_id}/jump ──────────────────────

    @PostMapping("/{module}/threads/{thread_id}/jump")
    public Map<String, Object> jumpBranch(@PathVariable("module") String module,
                                          @PathVariable("thread_id") String threadId,
                                          @RequestBody JumpRequest body,
                                          @RequestHeader(value = "X-User-Id", required = false)
                                          String userIdHeader,
                                          @RequestHeader(value = "X-User-Sig", required = false)
                                          String sigHeader,
                                          @RequestHeader(value = "X-User-Timestamp", required = false)
                                          String tsHeader,
                                          @RequestHeader(value = "X-User-Nonce", required = false)
                                          String nonceHeader) {
        String userId = user(userIdHeader, sigHeader, tsHeader, nonceHeader);
        validateThreadId(threadId);
        if (body == null || body.node_id() == null || body.node_id().length() > 32) {
            throw new HttpError(422, ErrorCode.VALIDATION, "node_id 格式非法（≤32 字符）");
        }
        knownModuleOr404(module);
        CoreStore store = storeOr503();
        threadOwnerOr404(module, threadId, userId);
        String fullThreadId = TreeService.fullThreadId(module, threadId);
        CompiledGraph graph = runtime.graph(module);
        RunConfig config = config(fullThreadId, userId);
        try (TreeService.Lock ignored = TreeService.writeLock(runtime.redis(), fullThreadId)) {
            TreeService.ensureThreadTree(store, graph, config, fullThreadId);
            List<MessageNodeRecord> nodes = store.listNodes(fullThreadId, false);
            try {
                TreeNodes.buildPath(nodes, body.node_id());
            } catch (TreeNodes.TreeError e) {
                throw new HttpError(404, ErrorCode.NOT_FOUND,
                        "跳转节点不存在：" + body.node_id());
            }
            store.setCurrentNode(fullThreadId, body.node_id());
        } catch (TreeService.TreeBusyError e) {
            throw new HttpError(503, ErrorCode.THREAD_BUSY, e.getMessage());
        }
        return Map.of("thread_id", threadId, "current_node_id", body.node_id());
    }

    // ── GET /{module}/threads/{thread_id}/export ─────────────────────

    @GetMapping("/{module}/threads/{thread_id}/export")
    public Map<String, Object> exportTree(@PathVariable("module") String module,
                                          @PathVariable("thread_id") String threadId,
                                          @RequestParam(value = "format", required = false,
                                                  defaultValue = "md") String format,
                                          @RequestHeader(value = "X-User-Id", required = false)
                                          String userIdHeader,
                                          @RequestHeader(value = "X-User-Sig", required = false)
                                          String sigHeader,
                                          @RequestHeader(value = "X-User-Timestamp", required = false)
                                          String tsHeader,
                                          @RequestHeader(value = "X-User-Nonce", required = false)
                                          String nonceHeader) {
        String userId = user(userIdHeader, sigHeader, tsHeader, nonceHeader);
        validateThreadId(threadId);
        if (!"md".equals(format) && !"json".equals(format)) {
            throw new HttpError(422, ErrorCode.VALIDATION, "format 仅支持 md|json");
        }
        knownModuleOr404(module);
        CoreStore store = storeOr503();
        threadOwnerOr404(module, threadId, userId);
        String fullThreadId = TreeService.fullThreadId(module, threadId);
        CompiledGraph graph = runtime.graph(module);
        RunConfig config = config(fullThreadId, userId);
        List<MessageNodeRecord> nodes;
        String pointer;
        String title;
        try (TreeService.Lock ignored = TreeService.writeLock(runtime.redis(), fullThreadId)) {
            nodes = TreeService.ensureThreadTree(store, graph, config, fullThreadId);
            pointer = store.getCurrentNode(fullThreadId);
            var entry = store.getThreadIndex(fullThreadId);
            title = entry == null || entry.title() == null || entry.title().isEmpty()
                    ? threadId : entry.title();
        } catch (TreeService.TreeBusyError e) {
            throw new HttpError(503, ErrorCode.THREAD_BUSY, e.getMessage());
        }
        List<Map<String, Object>> serialized = new ArrayList<>();
        for (MessageNodeRecord node : nodes) {
            serialized.add(serializeNode(node, true));
        }
        if ("json".equals(format)) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("thread_id", threadId);
            payload.put("current_node_id", pointer);
            payload.put("title", title);
            payload.put("nodes", serialized);
            return payload;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("thread_id", threadId);
        out.put("format", "md");
        out.put("content", renderMarkdown(title.isEmpty() ? threadId : title, nodes, pointer));
        return out;
    }

    // ── 序列化（wire 契约对齐 Python serialize_node） ────────────────

    /** 存储角色 → 前端命名（树 API 与历史接口一致：ai → assistant）。 */
    private static String frontRole(String role) {
        return "ai".equals(role) ? "assistant" : role;
    }

    /** 节点展示文本（多段 content 提取文本段；JSON 段取 text 字段拼接）。 */
    private static String nodeText(MessageNodeRecord node) {
        String content = node.content() == null ? "" : node.content();
        if (!node.contentJson()) {
            return content;
        }
        StringBuilder text = new StringBuilder();
        for (Map<?, ?> seg : TreeNodes.fromJsonList(content)) {
            Object value = seg.get("text");
            if (value != null) {
                if (text.length() > 0) {
                    text.append(' ');
                }
                text.append(value);
            }
        }
        return text.toString();
    }

    /** 树面板预览（单行截断 80）。 */
    private static String preview(String text) {
        String flat = String.join(" ", text.split("\\s+"));
        return flat.length() <= 80 ? flat : flat.substring(0, 79) + "…";
    }

    /** 树 API 的节点序列化（字段面逐一对齐 Python serialize_node）。 */
    Map<String, Object> serializeNode(MessageNodeRecord node, boolean withContent) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("node_id", node.nodeId());
        out.put("parent_id", node.parentId());
        out.put("role", frontRole(node.role()));
        out.put("seq", node.seq());
        out.put("label", node.label() == null ? "" : node.label());
        out.put("starred", node.starred());
        out.put("archived", node.archived());
        out.put("created_at", (long) (node.createdAt() * 1000));
        out.put("deleted", node.deletedAt() != null);
        if ("tool".equals(node.role())) {
            out.put("tool_call_id", node.toolCallId() == null ? "" : node.toolCallId());
            out.put("status", "error".equals(node.status()) ? "error" : "ok");
        }
        if (withContent) {
            out.put("content", nodeText(node));
            if ("human".equals(node.role())) {
                List<Map<?, ?>> attachments =
                        TreeNodes.fromJsonList(node.attachmentsJson() == null
                                ? "[]" : node.attachmentsJson());
                if (!attachments.isEmpty()) {
                    out.put("attachments", attachments);
                }
            }
            if ("ai".equals(node.role())) {
                List<Map<?, ?>> toolCalls =
                        TreeNodes.fromJsonList(node.toolCallsJson() == null
                                ? "[]" : node.toolCallsJson());
                if (!toolCalls.isEmpty()) {
                    out.put("tool_calls", toolCalls);
                }
            }
        } else {
            out.put("preview", preview(nodeText(node)));
        }
        return out;
    }

    // ── 子树与 Markdown 辅助 ────────────────────────────────────────

    /** 以 rootId 为根的子树节点 id 集合（含根；只算传入节点集内的）。 */
    private static Set<String> subtreeIds(List<MessageNodeRecord> nodes, String rootId) {
        Map<String, List<MessageNodeRecord>> children = TreeNodes.childrenIndex(nodes);
        Set<String> ids = new HashSet<>();
        List<String> stack = new ArrayList<>();
        stack.add(rootId);
        while (!stack.isEmpty()) {
            String current = stack.remove(stack.size() - 1);
            ids.add(current);
            List<MessageNodeRecord> kids = children.get(current);
            if (kids != null) {
                for (MessageNodeRecord child : kids) {
                    stack.add(child.nodeId());
                }
            }
        }
        return ids;
    }

    /** buildPath 的容错包装（断链返回空路径）。 */
    private static List<MessageNodeRecord> safePath(List<MessageNodeRecord> nodes, String leafId) {
        try {
            return TreeNodes.buildPath(nodes, leafId);
        } catch (TreeNodes.TreeError e) {
            return List.of();
        }
    }

    /** 单节点 Markdown 行（- `role` ★label text 形态）。 */
    private static String mdLine(MessageNodeRecord node) {
        String text = nodeText(node);
        StringBuilder line = new StringBuilder("- `").append(frontRole(node.role())).append('`');
        if (node.starred()) {
            line.append("★");
        }
        if (node.label() != null && !node.label().isEmpty()) {
            line.append(' ').append(node.label());
        }
        if (text != null && !text.isEmpty()) {
            String flat = String.join(" ", text.split("\\s+"));
            if (flat.length() > 200) {
                flat = flat.substring(0, 199) + "…";
            }
            line.append(' ').append(flat);
        }
        return line.toString();
    }

    /**
     * 整棵树渲染为 Markdown：主线（当前路径）+ 每条旁支一个章节（形态
     * 逐字节对齐 Python render_tree_markdown——e2e 断言「## 主线」与
     * 「## 分支「」标题文本）。软删节点不进导出。
     */
    static String renderMarkdown(String title, List<MessageNodeRecord> nodes, String pointer) {
        Map<String, List<MessageNodeRecord>> children = TreeNodes.childrenIndex(nodes);
        Map<String, MessageNodeRecord> byId = new LinkedHashMap<>();
        for (MessageNodeRecord node : nodes) {
            byId.put(node.nodeId(), node);
        }
        List<MessageNodeRecord> mainPath = new ArrayList<>();
        if (pointer != null && byId.containsKey(pointer)) {
            mainPath = safePath(nodes, pointer);
        }
        Set<String> onMain = new HashSet<>();
        for (MessageNodeRecord node : mainPath) {
            onMain.add(node.nodeId());
        }
        Set<String> rendered = new HashSet<>(onMain);

        List<String> lines = new ArrayList<>();
        lines.add("# " + title);
        lines.add("");
        lines.add("## 主线");
        lines.add("");
        for (MessageNodeRecord node : mainPath) {
            lines.add(mdLine(node));
        }

        // 旁支 = 存活节点里不在主线上的，按父节点（主线/已渲染旁支）分组
        // 切章节，深度优先展开；章节标题 = 分支头（label 或 id 前 8 位）
        // + 星标 + 分叉自标注（形态逐字节对齐 Python render_tree_markdown）。
        List<String> parents = new ArrayList<>();
        for (MessageNodeRecord node : mainPath) {
            parents.add(node.nodeId());
        }
        parents.add(null);
        for (String parentId : parents) {
            List<MessageNodeRecord> kids = children.get(parentId);
            if (kids == null) {
                continue;
            }
            List<MessageNodeRecord> branches = new ArrayList<>();
            for (MessageNodeRecord child : kids) {
                if (child.deletedAt() == null && !rendered.contains(child.nodeId())) {
                    branches.add(child);
                }
            }
            if (branches.isEmpty()) {
                continue;
            }
            String parentLabel;
            if (parentId == null) {
                parentLabel = "会话开头";
            } else if (onMain.contains(parentId)) {
                parentLabel = "主线";
            } else {
                parentLabel = "上游分支";
            }
            for (MessageNodeRecord head : branches) {
                rendered.add(head.nodeId());
                String headLabel = head.label() == null || head.label().isEmpty()
                        ? head.nodeId().substring(0, Math.min(8, head.nodeId().length()))
                        : head.label();
                lines.add("");
                lines.add("## 分支「" + headLabel + "」"
                        + (head.starred() ? " ★" : "") + "（分叉自" + parentLabel + "）");
                lines.add("");
                lines.add(mdLine(head));
                renderSubtree(children, head.nodeId(), rendered, lines);
            }
        }
        return String.join("\n", lines);
    }

    private static void renderSubtree(Map<String, List<MessageNodeRecord>> children,
                                      String nodeId, Set<String> rendered,
                                      List<String> lines) {
        List<MessageNodeRecord> kids = children.get(nodeId);
        if (kids == null) {
            return;
        }
        for (MessageNodeRecord child : kids) {
            if (child.deletedAt() != null || rendered.contains(child.nodeId())) {
                continue;
            }
            rendered.add(child.nodeId());
            lines.add(mdLine(child));
            renderSubtree(children, child.nodeId(), rendered, lines);
        }
    }
}
