package io.github.paopaonb666.agentbase.extensions.filestore;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import io.github.paopaonb666.agentbase.core.config.Settings;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 上传附件存储测试：save→getMany 往返（含字节相等）、bindThread 与孤儿
 * 清理、deleteForThread/deleteFile、user_id 属主过滤与可见清单。
 *
 * <p>ADR-016 移除 SQLite 后端后，逻辑用例跑在 memory 后端；MySQL 后端
 * 需要活体服务器，由集成环境覆盖（构造不建连的装配分派仍在此锁定）。
 */
class FilestoreTest {

    /** 含 0 与负字节的二进制载荷：证明 BLOB 往返不经过文本编解码。 */
    private static final byte[] BYTES = {0, 1, 2, -1, 127, -128, 42};

    // ── 装配辅助 ─────────────────────────────────────────────────────

    private static Settings settings(String backend) {
        Settings s = new Settings();
        s.checkpointer.backend = backend;
        return s;
    }

    /** 一条测试附件（threadId 传 "" 表示未绑定孤儿候选）。 */
    private static UploadedFileInfo info(String fileId, String threadId, String userId,
                                         String module, String warning) {
        return new UploadedFileInfo(fileId, threadId, module, userId, fileId + ".pdf", "pdf",
                3, 12, false, BYTES.length * 2, warning, "提取文本-" + fileId, BYTES);
    }

    private static List<String> ids(List<UploadedFileInfo> infos) {
        return infos.stream().map(UploadedFileInfo::fileId).toList();
    }

    // ── 工厂分派 ─────────────────────────────────────────────────────

    @Test
    void factoryDispatchFollowsCheckpointerBackend() {
        try (UploadedFileStore memory = UploadedFileStores.build(settings("memory"))) {
            assertInstanceOf(UploadedFileStores.MemoryUploadedFileStore.class, memory);
        }
        // mysql 构造不建连接（首写才建表），与 Python 侧 __init__ 一致。
        assertInstanceOf(UploadedFileStores.MySqlUploadedFileStore.class,
                UploadedFileStores.build(settings("mysql")));
        // 未知后端（含已移除的 sqlite）返回 null（附件功能停用；Settings 校验层通常先拦）。
        assertNull(UploadedFileStores.build(settings("redis")));
        assertNull(UploadedFileStores.build(settings("sqlite")));
    }

    // ── save→getMany 往返 ────────────────────────────────────────────

    @Test
    void memoryRoundTripPreservesBytesAndRequestOrder() {
        try (UploadedFileStore store = UploadedFileStores.build(settings("memory"))) {
            UploadedFileInfo a = info("f-a", "", "u1", "chat", "");
            UploadedFileInfo b = info("f-b", "t1", "u2", "writer", "");
            store.save(a);
            store.save(b);

            // 请求顺序（b 在前）即返回顺序；缺失 id 静默跳过。
            List<UploadedFileInfo> got = store.getMany(List.of("f-b", "missing", "f-a"));
            assertEquals(List.of("f-b", "f-a"), ids(got));
            assertArrayEquals(BYTES, got.get(0).content());
            assertEquals("提取文本-f-b", got.get(0).extractedText());
            assertEquals("u2", got.get(0).userId());
            assertEquals("t1", got.get(0).threadId());

            // memory 后端保留精确的 createdAt（epoch 秒）。
            assertEquals(a.createdAt(), store.getMany(List.of("f-a")).get(0).createdAt(), 1e-9);
        }
    }

    // ── meta() HTTP 视图 ─────────────────────────────────────────────

    @Test
    void metaKeysMatchPythonView() {
        UploadedFileInfo withWarning = new UploadedFileInfo("f1", "", "chat", "u1", "doc.pdf",
                "pdf", 5, 9, true, 123, "扫描件无文本", "全文不应出现在 meta", BYTES);
        Map<String, Object> meta = withWarning.meta();
        // 键集与顺序逐键对齐 Python meta()：无 content / extracted_text / thread_id。
        assertEquals(List.of("file_id", "filename", "format", "pages", "text_len",
                        "truncated", "user_id", "warning"),
                List.copyOf(meta.keySet()));
        assertEquals("f1", meta.get("file_id"));
        assertEquals("doc.pdf", meta.get("filename"));
        assertEquals("pdf", meta.get("format"));
        assertEquals(5, meta.get("pages"));
        assertEquals(123, meta.get("text_len"));
        assertEquals(Boolean.TRUE, meta.get("truncated"));
        assertEquals("u1", meta.get("user_id"));
        assertEquals("扫描件无文本", meta.get("warning"));

        // 空警告时不携带 warning 键（对应 Python 的条件展开）。
        UploadedFileInfo noWarning = new UploadedFileInfo("f2", "", "chat", "u1", "doc.pdf",
                "pdf", null, null, false, 0, "", "", new byte[0]);
        Map<String, Object> meta2 = noWarning.meta();
        assertEquals(List.of("file_id", "filename", "format", "pages", "text_len",
                        "truncated", "user_id"),
                List.copyOf(meta2.keySet()));
        assertNull(meta2.get("pages")); // 未知页数 → None 语义（键在、值为 null）
    }

    // ── 绑定与孤儿清理 ───────────────────────────────────────────────

    @Test
    void memoryPurgeUsesEpochSecondsCutoff() {
        try (UploadedFileStore store = UploadedFileStores.build(settings("memory"))) {
            double now = System.currentTimeMillis() / 1000.0;
            // 直接以旧 createdAt 构造（memory 后端的确定性时间源）。
            store.save(new UploadedFileInfo("old-orphan", "", "chat", "u1", "a.pdf", "pdf",
                    null, null, false, 0, "", "", new byte[0], now - 25 * 3600));
            store.save(new UploadedFileInfo("old-bound", "t-old", "chat", "u1", "b.pdf", "pdf",
                    null, null, false, 0, "", "", new byte[0], now - 25 * 3600));
            store.save(new UploadedFileInfo("fresh-orphan", "", "chat", "u1", "c.pdf", "pdf",
                    null, null, false, 0, "", "", new byte[0], now));

            assertEquals(1, store.purgeOrphans());
            assertEquals(List.of("old-bound", "fresh-orphan"),
                    ids(store.getMany(List.of("old-orphan", "old-bound", "fresh-orphan"))));

            // 自定义窗口：maxAgeHours=0 连 1 秒前的孤儿也清（窗口可注入）。
            // 重新登记 fresh-orphan 为 2 秒前，使 0 小时窗口的清理范围
            // 确定性覆盖 fresh-orphan + fresh2（避免时钟分辨率竞态）。
            store.save(new UploadedFileInfo("fresh-orphan", "", "chat", "u1", "c.pdf", "pdf",
                    null, null, false, 0, "", "", new byte[0], now - 2));
            store.save(new UploadedFileInfo("fresh2", "", "chat", "u1", "d.pdf", "pdf",
                    null, null, false, 0, "", "", new byte[0], now - 1));
            assertEquals(2, store.purgeOrphans(0));
            assertTrue(store.getMany(List.of("fresh2", "fresh-orphan")).isEmpty());
        }
    }

    // ── 删除 ─────────────────────────────────────────────────────────

    @Test
    void deleteForThreadAndDeleteFile() {
        try (UploadedFileStore store = UploadedFileStores.build(settings("memory"))) {
            store.save(info("f1", "", "u1", "chat", ""));
            store.save(info("f2", "", "u1", "chat", ""));
            store.save(info("f3", "", "u1", "chat", ""));
            store.bindThread(List.of("f1", "f2"), "t1");
            store.bindThread(List.of("f3"), "t2");

            // 级联删 t1：f1/f2 消失，f3 不受影响。
            store.deleteForThread("t1");
            assertEquals(List.of("f3"), ids(store.getMany(List.of("f1", "f2", "f3"))));
            store.deleteForThread("t-missing"); // 无命中也不报错

            // 单文件撤销：只有第一次返回 true。
            assertTrue(store.deleteFile("f3"));
            assertFalse(store.deleteFile("f3"));
            assertTrue(store.getMany(List.of("f3")).isEmpty());
        }
    }

    // ── 属主与模块过滤 ───────────────────────────────────────────────

    @Test
    void listForUserFiltersOwnerModuleAndLimit() {
        try (UploadedFileStore store = UploadedFileStores.build(settings("memory"))) {
            store.save(info("u1-chat-1", "", "u1", "chat", ""));
            store.save(info("u1-chat-2", "", "u1", "chat", ""));
            store.save(info("u1-writer", "", "u1", "writer", ""));
            store.save(info("u2-chat", "", "u2", "chat", ""));

            // 属主过滤：别人的文件不可见。
            List<UploadedFileInfo> mine = store.listForUser("u1");
            assertEquals(3, mine.size());
            assertTrue(mine.stream().allMatch(g -> g.userId().equals("u1")));
            assertTrue(store.listForUser("ghost").isEmpty());

            // 模块过滤与 limit（limit 下限 1）。
            assertEquals(2, store.listForUser("u1", "chat", 200).size());
            assertEquals(1, store.listForUser("u1", "writer", 200).size());
            assertEquals(2, store.listForUser("u1", null, 2).size());
            assertEquals(1, store.listForUser("u1", null, 0).size());

            // 默认重载（对应 Python list_for_user(user_id) 的默认参数）。
            assertEquals(3, store.listForUser("u1").size());
        }
    }

    // ── 可见清单（L92/R4-b）：tool_result 哨兵行排除 ─────────────────

    @Test
    void toolResultSentinelRowsExcludedFromVisibleList() {
        // 哨兵行（#6 外置）不是知识文件：listVisibleForUser 恒排除；
        // 三参 listForUser 按模块精确查询仍可见（级联/审计路径不回归）。
        try (UploadedFileStore store = UploadedFileStores.build(settings("memory"))) {
            store.save(info("f-chat", "", "u1", "chat", ""));
            store.save(info("f-tool", "chat:t1", "u1", UploadedFileStore.TOOL_RESULT_MODULE, ""));
            store.save(info("f-writer", "", "u1", "writer", ""));
            List<String> visible = ids(store.listVisibleForUser("u1"));
            assertTrue(visible.contains("f-chat") && visible.contains("f-writer"),
                    "真实文件保留：" + visible);
            assertTrue(!visible.contains("f-tool"), "哨兵行必须被排除：" + visible);
            assertEquals(List.of("f-tool"),
                    ids(store.listForUser("u1", UploadedFileStore.TOOL_RESULT_MODULE, 200)),
                    "按模块查询哨兵行仍可见（删除走线程级联，查询面不回归）");
        }
    }

    @Test
    void bindThreadDoesNotOverwriteOtherThread() {
        // S5：已被其他线程绑定的附件不覆写（防跨线程级联删除）。
        try (UploadedFileStore store = UploadedFileStores.build(settings("memory"))) {
            store.save(info("f1", "", "u1", "chat", ""));
            store.bindThread(List.of("f1"), "t1");
            store.bindThread(List.of("f1"), "t2");
            assertEquals("t1", store.getMany(List.of("f1")).get(0).threadId());
        }
    }
}
