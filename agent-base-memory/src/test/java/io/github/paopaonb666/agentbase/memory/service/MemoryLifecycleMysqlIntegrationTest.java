package io.github.paopaonb666.agentbase.memory.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.security.Identity;
import io.github.paopaonb666.agentbase.core.security.TenantContext;
import io.github.paopaonb666.agentbase.core.storage.MySqlPools;
import io.github.paopaonb666.agentbase.memory.embeddings.EmbeddingClient;
import io.github.paopaonb666.agentbase.memory.store.MemoryStore;
import io.github.paopaonb666.agentbase.memory.store.MemoryStores;
import io.github.paopaonb666.agentbase.memory.store.Models;
import io.github.paopaonb666.agentbase.memory.store.TenantScopedMemoryStore;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * P0-3 动作 A：真 MySQL 记忆生命周期破坏性演练（一次性数据库
 * {@code agent_base_drill}，不触碰生产库 {@code agent_base}）。
 *
 * <p>覆盖多租户（同 userId 不同租户）数据、敏感内容拒绝、向量列、版本回滚、
 * 线程清理（保留/彻底）、保留期清理、隐私擦除与跨租户零影响；所有断言只
 * 记录计数/标记，不写真实内容。设置 {@code DRILL_EVIDENCE_OUT} 时输出脱敏
 * JSON 证据。
 */
class MemoryLifecycleMysqlIntegrationTest {

    private static final String HOST = env("CHECKPOINTER_MYSQL_HOST", "127.0.0.1");
    private static final int PORT = Integer.parseInt(env("CHECKPOINTER_MYSQL_PORT", "3306"));
    private static final String USER = env("CHECKPOINTER_MYSQL_USER", "root");
    private static final String PASSWORD = env("CHECKPOINTER_MYSQL_PASSWORD", "agent_test_pw");
    private static final String DATABASE = env("DRILL_MYSQL_DATABASE", "agent_base_drill");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> TABLES = List.of(
            "memories", "memory_blocks", "session_summaries", "doc_chunks",
            "memory_ops", "memory_versions", "memory_pipeline_jobs");

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isEmpty() ? fallback : value;
    }

    private static String serverUrl() {
        return "jdbc:mysql://" + HOST + ":" + PORT
                + "/?useUnicode=true&characterEncoding=utf8&allowPublicKeyRetrieval=true&useSSL=false";
    }

    private static String dbUrl() {
        return MySqlPools.jdbcUrl(HOST, PORT, DATABASE);
    }

    private static boolean available() {
        try (Connection conn = DriverManager.getConnection(serverUrl(), USER, PASSWORD)) {
            return conn.isValid(3);
        } catch (SQLException e) {
            return false;
        }
    }

    private static void assumeMysql() {
        if (available()) {
            return;
        }
        String message = "MySQL 8 不可用（" + HOST + ":" + PORT + "/" + DATABASE
                + "）；真 MySQL 记忆生命周期演练需要可用的 MySQL 8 服务";
        if ("true".equalsIgnoreCase(System.getenv("REQUIRE_MYSQL_IT"))
                || "true".equalsIgnoreCase(System.getenv("CI"))) {
            fail(message);
        }
        Assumptions.assumeTrue(false, message);
    }

    private static void prepareDatabase() throws SQLException {
        try (Connection server = DriverManager.getConnection(serverUrl(), USER, PASSWORD);
             Statement st = server.createStatement()) {
            st.execute("CREATE DATABASE IF NOT EXISTS `" + DATABASE
                    + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        }
        try (Connection conn = DriverManager.getConnection(dbUrl(), USER, PASSWORD);
             Statement st = conn.createStatement()) {
            for (String table : TABLES) {
                st.execute("DROP TABLE IF EXISTS `" + table + "`");
            }
        }
    }

    private static Settings settings() {
        return Settings.load(Map.of(
                "ENV", "development",
                "CHECKPOINTER_BACKEND", "mysql",
                "CHECKPOINTER_MYSQL_HOST", HOST,
                "CHECKPOINTER_MYSQL_PORT", String.valueOf(PORT),
                "CHECKPOINTER_MYSQL_USER", USER,
                "CHECKPOINTER_MYSQL_PASSWORD", PASSWORD,
                "CHECKPOINTER_MYSQL_DATABASE", DATABASE), null);
    }

    private static EmbeddingClient embedder() {
        return new EmbeddingClient() {
            @Override
            public Integer dims() {
                return 4;
            }

            @Override
            public List<List<Float>> embed(List<String> texts) {
                return texts.stream().map(t -> List.of(0.1f, 0.2f, 0.3f, 0.4f)).toList();
            }

            @Override
            public boolean probe() {
                return true;
            }
        };
    }

    private static void asTenant(String tenant, Runnable action) {
        TenantContext.set(new Identity(tenant, "drill-user", Set.of("user"), Set.of(), "api_key"));
        try {
            action.run();
        } finally {
            TenantContext.clear();
        }
    }

    private static long count(String sql, Object... params) throws SQLException {
        try (Connection conn = DriverManager.getConnection(dbUrl(), USER, PASSWORD);
             PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private static long tableCount(String table) throws SQLException {
        return count("SELECT COUNT(*) FROM `" + table + "`");
    }

    private static Map<String, Long> tenantCounts(String scopedUser) throws SQLException {
        Map<String, Long> out = new LinkedHashMap<>();
        out.put("memories", count("SELECT COUNT(*) FROM memories WHERE user_id = ?", scopedUser));
        out.put("memory_blocks", count("SELECT COUNT(*) FROM memory_blocks WHERE user_id = ?", scopedUser));
        out.put("session_summaries", count("SELECT COUNT(*) FROM session_summaries WHERE user_id = ?", scopedUser));
        out.put("doc_chunks", count("SELECT COUNT(*) FROM doc_chunks WHERE user_id = ?", scopedUser));
        out.put("memory_ops", count("SELECT COUNT(*) FROM memory_ops WHERE user_id = ?", scopedUser));
        out.put("memory_versions", count("SELECT COUNT(*) FROM memory_versions WHERE user_id = ?", scopedUser));
        return out;
    }

    @Test
    void memoryLifecycleDrillOnRealMysql() throws Exception {
        assumeMysql();
        prepareDatabase();
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("database", DATABASE);
        evidence.put("mysql_host", HOST);
        evidence.put("mysql_port", PORT);
        try {
            Settings settings = settings();
            MemoryStore rawStore = MemoryStores.build(settings);
            assertNotNull(rawStore);
            MemoryStore store = new TenantScopedMemoryStore(rawStore);
            MemoryService service = new MemoryService(store, embedder(), settings, null, null);
            double now = Models.now();
            double old = now - 100_000.0;

            Models.MemoryRecord m1;
            Models.MemoryRecord m2;
            Models.MemoryRecord m4;
            Models.MemoryRecord m3;
            TenantContext.set(new Identity("t1", "drill-user", Set.of("user"), Set.of(), "api_key"));
            try {
                // ── 租户 t1 造数：两条线程记忆 + 版本/回滚 + 块/摘要/分块/审计 ──
                m1 = service.addMemory("drill-user", "chat", "T1-ALPHA-MARKER 记忆一",
                        "semantic", List.of("t1"), 0.5, "chat:drill-t1-a");
                m2 = service.addMemory("drill-user", "chat", "T1-BETA-MARKER 记忆二",
                        "semantic", List.of("t1"), 0.5, "chat:drill-t1-b");
                m4 = service.addMemory("drill-user", "chat", "T1-DELETE-MARKER 待删记忆",
                        "semantic", List.of("t1"), 0.5, "chat:drill-t1-b");

                // 版本回滚：update 产生第二版，restoreVersion 回到首版。
                service.updateMemory(m1.memoryId(), "T1-ALPHA-MARKER 记忆一 v2", null, null, null, "update");
                List<Models.MemoryVersion> versions = service.listVersions(m1.memoryId(), 10);
                Models.MemoryVersion first = versions.stream()
                        .filter(v -> "create".equals(v.op())).findFirst().orElseThrow();
                Models.MemoryRecord restored = service.restoreVersion(m1.memoryId(), first.versionId());
                assertNotNull(restored);
                assertEquals("T1-ALPHA-MARKER 记忆一", restored.content());
                assertTrue(service.listVersions(m1.memoryId(), 10).stream()
                        .anyMatch(v -> "restore".equals(v.op())));

                // 记忆块 / 滚动摘要 / 知识分块 / 审计 / 旧审计（保留期清理用）。
                service.putBlock("drill-user", "chat", "profile", "T1-BLOCK-MARKER", 2000);
                store.upsertSummary(new Models.SessionSummary("drill-user", "chat:drill-t1-a", "T1-SUMMARY-MARKER"));
                store.putChunks(List.of(
                        new Models.DocChunk("chunk-t1-a", "file-t1", "chat:drill-t1-a",
                                "drill-user", "chat", 0, "T1-CHUNK-MARKER"),
                        new Models.DocChunk("chunk-t1-b", "file-t1", "chat:drill-t1-b",
                                "drill-user", "chat", 1, "T1-CHUNK-MARKER-B")));
                service.recordOp("extract", "drill-user", "chat", "chat:drill-t1-a",
                        Map.of("source", "drill"), "ok", "", 3);
                store.recordOp(new Models.MemoryOp("old-op-t1", "extract", "drill-user",
                        "chat", "", Map.of(), "ok", "", 1, old));
                store.recordVersion(new Models.MemoryVersion("old-ver-t1", m2.memoryId(),
                        "drill-user", "update", "旧版本内容", "", "active", old));

                // 敏感内容红线：拒绝入库。
                assertThrows(Models.MemoryStoreError.class, () -> service.addMemory(
                        "drill-user", "chat", "api key sk-abcdefghijklmnop1234",
                        "semantic", List.of(), 0.5, "chat:drill-t1-a"));
            } finally {
                TenantContext.clear();
            }

            // ── 租户 t2（同 userId 不同租户）造数 ──
            try {
                TenantContext.set(new Identity("t2", "drill-user", Set.of("user"), Set.of(), "api_key"));
                m3 = service.addMemory("drill-user", "chat", "T2-GAMMA-MARKER 记忆三",
                        "semantic", List.of("t2"), 0.5, "chat:drill-t2-a");
                service.putBlock("drill-user", "chat", "profile", "T2-BLOCK-MARKER", 2000);
                store.upsertSummary(new Models.SessionSummary("drill-user", "chat:drill-t2-a", "T2-SUMMARY-MARKER"));
                store.putChunks(List.of(new Models.DocChunk("chunk-t2-a", "file-t2", "chat:drill-t2-a",
                        "drill-user", "chat", 0, "T2-CHUNK-MARKER")));
                service.recordOp("extract", "drill-user", "chat", "chat:drill-t2-a",
                        Map.of("source", "drill"), "ok", "", 3);
                store.recordOp(new Models.MemoryOp("old-op-t2", "extract", "drill-user",
                        "chat", "", Map.of(), "ok", "", 1, old));
                store.recordVersion(new Models.MemoryVersion("old-ver-t2", m3.memoryId(),
                        "drill-user", "update", "旧版本内容", "", "active", old));
            } finally {
                TenantContext.clear();
            }

            Map<String, Long> t1Before = tenantCounts("t1:drill-user");
            Map<String, Long> t2Before = tenantCounts("t2:drill-user");
            evidence.put("t1_counts_before", t1Before);
            evidence.put("t2_counts_before", t2Before);
            assertEquals(3L, t1Before.get("memories"));
            assertEquals(1L, t2Before.get("memories"));
            assertEquals(1L, count("SELECT COUNT(*) FROM memories WHERE memory_id = ? AND embedding IS NOT NULL AND embedding_dim = 4",
                    m1.memoryId()), "向量列应已落库");
            assertEquals(0L, count("SELECT COUNT(*) FROM memories WHERE content LIKE ?", "%sk-abcdefghijklmnop1234%"),
                    "敏感内容不得入库");

            TenantContext.set(new Identity("t1", "drill-user", Set.of("user"), Set.of(), "api_key"));
            try {
                // 跨租户检索隔离。
                assertTrue(service.search("drill-user", "chat", "T1-ALPHA-MARKER", 10).stream()
                        .anyMatch(r -> "T1-ALPHA-MARKER 记忆一".equals(String.valueOf(r.get("content")))));
                assertTrue(service.search("drill-user", "chat", "T2-GAMMA-MARKER", 10).stream()
                                .noneMatch(r -> String.valueOf(r.get("content")).contains("T2-GAMMA-MARKER")),
                        "t1 不得检索到 t2 记忆");
                assertTrue(service.listMemories("drill-user", "chat", false, null, null, 50, false)
                        .stream().noneMatch(r -> r.content().contains("T2-GAMMA-MARKER")));
                TenantContext.set(new Identity("t2", "drill-user", Set.of("user"), Set.of(), "api_key"));
                try {
                    assertTrue(service.search("drill-user", "chat", "T2-GAMMA-MARKER", 10).stream()
                            .anyMatch(r -> "T2-GAMMA-MARKER 记忆三".equals(String.valueOf(r.get("content")))));
                    assertTrue(service.search("drill-user", "chat", "T1-ALPHA-MARKER", 10).stream()
                                    .noneMatch(r -> String.valueOf(r.get("content")).contains("T1-ALPHA-MARKER")),
                            "t2 不得检索到 t1 记忆");
                } finally {
                    TenantContext.set(new Identity("t1", "drill-user", Set.of("user"), Set.of(), "api_key"));
                }

                // ── 线程清理（保留记忆语义）：摘要/分块随线程消失，记忆保留 ──
                service.purgeThread("chat:drill-t1-a");
                assertEquals(0L, count("SELECT COUNT(*) FROM session_summaries WHERE thread_id = ?", "chat:drill-t1-a"));
                assertEquals(0L, count("SELECT COUNT(*) FROM doc_chunks WHERE thread_id = ?", "chat:drill-t1-a"));
                assertEquals(1L, count("SELECT COUNT(*) FROM memories WHERE source_thread_id = ?", "chat:drill-t1-a"));

                // ── 单条删除：API/检索不可见 + 墓碑版本（审计留存） ──
                assertTrue(service.deleteMemory(m4.memoryId()));
                assertNull(service.getMemory(m4.memoryId()));
                assertTrue(service.listMemories("drill-user", "chat", false, null, null, 50, false)
                        .stream().noneMatch(r -> r.memoryId().equals(m4.memoryId())));
                assertTrue(service.listVersions(m4.memoryId(), 10).stream()
                        .anyMatch(v -> "delete".equals(v.op())));

                // ── 线程彻底清理（purgeMemories=true）：记忆 + 版本史级联清除 ──
                service.purgeThread("chat:drill-t1-a", true);
                assertEquals(0L, count("SELECT COUNT(*) FROM memories WHERE source_thread_id = ?", "chat:drill-t1-a"));
                assertEquals(0L, count("SELECT COUNT(*) FROM memory_versions WHERE memory_id = ?", m1.memoryId()));
                assertTrue(service.search("drill-user", "chat", "T1-ALPHA-MARKER", 10).stream()
                                .noneMatch(r -> String.valueOf(r.get("content")).contains("T1-ALPHA-MARKER")),
                        "彻底清理后检索不可见");

                // ── 审计保留期清理：旧 ops/versions 删除，近期保留 ──
                Map<String, Object> purged = service.purgeAudit(now - 3600.0);
                long purgedOps = ((Number) purged.get("memory_ops")).longValue();
                long purgedVersions = ((Number) purged.get("memory_versions")).longValue();
                evidence.put("purge_audit", Map.of("memory_ops", purgedOps, "memory_versions", purgedVersions));
                assertTrue(purgedOps >= 2, "应清理两条旧审计 op");
                assertTrue(purgedVersions >= 2, "应清理两条旧版本");
                assertEquals(0L, count("SELECT COUNT(*) FROM memory_ops WHERE op_id IN ('old-op-t1','old-op-t2')"));
                assertEquals(0L, count("SELECT COUNT(*) FROM memory_versions WHERE version_id IN ('old-ver-t1','old-ver-t2')"));
                assertTrue(count("SELECT COUNT(*) FROM memory_ops WHERE user_id = 't1:drill-user'") >= 1,
                        "近期审计保留");

                // ── 跨租户零影响：t1 的所有清理不得触碰 t2 ──
                Map<String, Long> t2Mid = tenantCounts("t2:drill-user");
                assertEquals(t2Before.get("memories"), t2Mid.get("memories"));
                assertEquals(t2Before.get("memory_blocks"), t2Mid.get("memory_blocks"));
                assertEquals(t2Before.get("session_summaries"), t2Mid.get("session_summaries"));
                assertEquals(t2Before.get("doc_chunks"), t2Mid.get("doc_chunks"));
                assertEquals(1L, count("SELECT COUNT(*) FROM memories WHERE memory_id = ? AND content LIKE 'T2-GAMMA-MARKER%'",
                        m3.memoryId()));

                // ── 隐私擦除：t1 用户全表清零，t2 仍不受影响 ──
                Map<String, Object> erased = service.eraseUserData("drill-user");
                evidence.put("erase_t1", erased);
            } finally {
                TenantContext.clear();
            }
            Map<String, Long> t1AfterErase = tenantCounts("t1:drill-user");
            evidence.put("t1_counts_after_erase", t1AfterErase);
            for (Map.Entry<String, Long> e : t1AfterErase.entrySet()) {
                assertEquals(0L, e.getValue(), "t1 表 " + e.getKey() + " 擦除后应无残留");
            }
            assertEquals(t2Before.get("memories"), tenantCounts("t2:drill-user").get("memories"),
                    "t2 记忆不得被 t1 擦除影响");

            // 擦除 t2 后全表无残留。
            TenantContext.set(new Identity("t2", "drill-user", Set.of("user"), Set.of(), "api_key"));
            try {
                service.eraseUserData("drill-user");
            } finally {
                TenantContext.clear();
            }
            Map<String, Long> totals = new LinkedHashMap<>();
            for (String table : TABLES) {
                totals.put(table, tableCount(table));
            }
            evidence.put("totals_after_all_erase", totals);
            for (Map.Entry<String, Long> e : totals.entrySet()) {
                assertEquals(0L, e.getValue(), "表 " + e.getKey() + " 应无残留");
            }
            evidence.put("status", "passed");
            service.close();
            store.close();
        } catch (Throwable t) {
            evidence.put("status", "failed");
            evidence.put("error", t.getClass().getSimpleName() + ": " + t.getMessage());
            throw t;
        } finally {
            String out = System.getenv("DRILL_EVIDENCE_OUT");
            if (out != null && !out.isBlank()) {
                Files.writeString(Path.of(out), MAPPER.writerWithDefaultPrettyPrinter()
                        .writeValueAsString(evidence), StandardCharsets.UTF_8);
            }
            try (Connection conn = DriverManager.getConnection(dbUrl(), USER, PASSWORD);
                 Statement st = conn.createStatement()) {
                for (String table : TABLES) {
                    st.execute("DROP TABLE IF EXISTS `" + table + "`");
                }
            } catch (Exception ignored) {
            }
        }
    }
}
