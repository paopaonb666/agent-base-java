package io.github.paopaonb666.agentbase.entrypoints.server.routes;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.github.paopaonb666.agentbase.core.storage.MessageNodeRecord;
import io.github.paopaonb666.agentbase.core.storage.tree.TreeNodes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 树路由的 wire 契约回归（ADR-013 Java 对等移植）：节点序列化形状
 * （前端命名 role=assistant）、导出 Markdown 的主线/分支章节标题、
 * 子树收集。端点级行为（属主 404/503/树锁）由 AgentsRoutesApproval
 * 系列与 e2e_tree_check 全链路覆盖；本层锁 wire 形状与纯函数。
 */
class TreeRoutesTest {

    private MessageNodeRecord node(String id, String parent, String role, String content,
                                   int seq, boolean deleted, String label, boolean starred) {
        return new MessageNodeRecord(id, "chat:t", parent, role, content, false, "[]",
                "", "", "", "[]", label, starred, false, 1000.0, seq,
                deleted ? 2000.0 : null, "");
    }

    @Test
    void serializeNodeUsesFrontendRoleNamingAndToolExtras() {
        TreeRoutes routes = new TreeRoutes(null, null);
        MessageNodeRecord ai = node("n1", null, "ai", "回答", 1, false, "", false);
        Map<String, Object> view = routes.serializeNode(ai, false);
        assertEquals("assistant", view.get("role"), "存储 role=ai → 前端命名 assistant");
        assertEquals("回答…".substring(0, 2), ((String) view.get("preview")).substring(0, 2),
                "with_content=false 出 preview");
        assertFalse((Boolean) view.get("deleted"));

        MessageNodeRecord tool = node("n2", "n1", "tool", "工具结果", 2, false, "", false);
        Map<String, Object> toolView = routes.serializeNode(tool, true);
        assertTrue(toolView.containsKey("tool_call_id"));
        assertEquals("ok", toolView.get("status"));
        assertTrue(toolView.containsKey("content"), "with_content=true 出全文");
    }

    @Test
    void markdownExportRendersMainLineAndBranchChapters() {
        List<MessageNodeRecord> nodes = List.of(
                node("root", null, "human", "第一问", 0, false, "", false),
                node("main-ai", "root", "ai", "主线回答", 1, false, "", false),
                node("br", "root", "human", "分岔问", 2, false, "起点", true),
                node("br-ai", "br", "ai", "分支回答", 3, false, "", false),
                node("dead", "root", "ai", "已删", 4, true, "", false));
        String md = TreeRoutes.renderMarkdown("会话标题", nodes, "main-ai");
        assertTrue(md.startsWith("# 会话标题"), md);
        assertTrue(md.contains("## 主线"), md);
        assertTrue(md.contains("- `human` 第一问"), md);
        assertTrue(md.contains("- `assistant` 主线回答"), md);
        assertTrue(md.contains("## 分支「起点」 ★（分叉自主线）"),
                "分支章节标题带 label/星标/分叉自主线标注：\n" + md);
        assertTrue(md.contains("分岔问"), md);
        assertTrue(md.contains("- `assistant` 分支回答"), md);
        assertFalse(md.contains("已删"), "软删节点不进导出");
    }

    @Test
    void historySerializationMatchesMessageShape() {
        TreeRoutes routes = new TreeRoutes(null, null);
        MessageNodeRecord human = node("h", null, "human", "问", 0, false, "", false);
        Map<String, Object> view = TreeNodes.serializeHistoryNode(human);
        assertEquals("human", view.get("role"));
        assertEquals("问", view.get("content"));
        assertEquals("h", view.get("node_id"));

        MessageNodeRecord ai = new MessageNodeRecord("a", "chat:t", "h", "ai", "答", false,
                "[{\"id\":\"c1\",\"name\":\"web_search\",\"arguments\":\"{}\"}]", "", "", "",
                "[]", "", false, false, 1.0, 1, null, "");
        Map<String, Object> aiView = TreeNodes.serializeHistoryNode(ai);
        assertEquals("assistant", aiView.get("role"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> calls = (List<Map<String, Object>>) aiView.get("tool_calls");
        assertEquals(1, calls.size());
        assertEquals("c1", calls.get(0).get("id"));
        assertEquals("web_search", calls.get(0).get("name"));
    }
}
