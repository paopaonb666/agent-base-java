package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.storage.CoreStore;
import io.github.paopaonb666.agentbase.core.storage.MysqlCoreStore;
import io.github.paopaonb666.agentbase.core.storage.MysqlSchema;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 真 MySQL 8 迁移测试：0013/0014 全列/索引、GET_LOCK 并发双实例、information_schema 条件 DDL。 */
class MysqlSchemaIntegrationTest {

    @BeforeEach
    void cleanDatabase() throws Exception {
        MysqlTestSupport.assumeAvailable();
        MysqlTestSupport.dropAll();
    }

    @Test
    void migrationCreatesAllRunTablesColumnsAndIndexes() throws Exception {
        MysqlTestSupport.ensureSchema();

        for (String table : List.of("runs", "run_events", "run_steers", "usage_records",
                "user_run_guards", "thread_deletions", "outbox_events", "task_idempotency",
                "thread_index", "core_schema_versions")) {
            assertTrue(MysqlTestSupport.tableExists(table), "缺少表 " + table);
        }
        for (String column : List.of("run_id", "user_id", "module", "graph_module", "thread_id",
                "kind", "mode", "profile", "status", "attempt", "outcome", "lease_owner",
                "lease_epoch", "lease_expires_at", "heartbeat_at", "resume_of",
                "consumed_by_run_id", "turn_node_id", "cancel_requested_at", "error_code",
                "error_message", "prompt_tokens", "completion_tokens", "llm_calls", "last_seq",
                "finalized_at", "created_at", "started_at", "ended_at", "updated_at",
                "dispatch_seq", "busy_retries", "queued_at", "events_pruned_before_seq",
                "finalizer_claim_token", "finalizer_claimed_at")) {
            assertTrue(columnsOf("runs").contains(column), "runs 缺少列 " + column);
        }
        for (String index : List.of("PRIMARY", "uk_runs_resume_of", "idx_runs_status_lease",
                "idx_runs_thread_status", "idx_runs_user_created", "idx_runs_user_status",
                "idx_runs_status_created", "idx_runs_status_queued")) {
            assertTrue(indexesOf("runs").contains(index), "runs 缺少索引 " + index);
        }
        assertEquals(0L, MysqlTestSupport.queryLong(
                "SELECT NON_UNIQUE FROM information_schema.STATISTICS"
                        + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'runs'"
                        + " AND INDEX_NAME = 'uk_runs_resume_of' LIMIT 1"));
        assertEquals(List.of("user_id", "created_at", "run_id"),
                indexColumns("runs", "idx_runs_user_created"));
        assertEquals(List.of("user_id", "status"), indexColumns("runs", "idx_runs_user_status"));
        assertEquals(List.of("status", "queued_at"), indexColumns("runs", "idx_runs_status_queued"));

        for (String column : List.of("run_id", "seq", "attempt", "event_type", "event_json",
                "created_at")) {
            assertTrue(columnsOf("run_events").contains(column), "run_events 缺列 " + column);
        }
        assertTrue(columnsOf("run_steers").contains("consumed_at"));
        assertTrue(columnsOf("usage_records").contains("attempt"));
        assertTrue(indexesOf("run_events").contains("idx_run_events_created"));
        assertTrue(indexesOf("usage_records").contains("idx_usage_run"));
        assertTrue(indexesOf("usage_records").contains("idx_usage_user_time"));
        assertTrue(indexesOf("usage_records").contains("idx_usage_created"));

        for (String column : List.of("available_at", "claimed_by", "claimed_at")) {
            assertTrue(columnsOf("outbox_events").contains(column), "outbox 缺列 " + column);
        }
        assertTrue(indexesOf("outbox_events").contains("idx_outbox_available"));
        assertEquals(List.of("status", "available_at"),
                indexColumns("outbox_events", "idx_outbox_available"));

        assertEquals("0011_drop_cost_usage,0012_middleware_tables,0013_run_engine,0014_usage_ledger,0015_run_inputs",
                versions());
    }

    @Test
    void conditionalDdlRepairsMissingColumnsAndIndexesWithoutIfNotExists() throws Exception {
        MysqlTestSupport.ensureSchema();
        try (Connection conn = MysqlTestSupport.connect(); Statement st = conn.createStatement()) {
            st.execute("ALTER TABLE outbox_events DROP COLUMN claimed_by");
            st.execute("ALTER TABLE outbox_events DROP INDEX idx_outbox_available");
            st.execute("ALTER TABLE usage_records DROP COLUMN attempt");
            st.execute("DELETE FROM core_schema_versions WHERE id IN ('0013_run_engine','0014_usage_ledger','0015_run_inputs')");
        }
        assertFalse(columnsOf("outbox_events").contains("claimed_by"));
        assertFalse(indexesOf("outbox_events").contains("idx_outbox_available"));
        assertFalse(columnsOf("usage_records").contains("attempt"));

        MysqlTestSupport.ensureSchema();

        assertTrue(columnsOf("outbox_events").contains("claimed_by"));
        assertTrue(indexesOf("outbox_events").contains("idx_outbox_available"));
        assertTrue(columnsOf("usage_records").contains("attempt"));
        assertEquals("0011_drop_cost_usage,0012_middleware_tables,0013_run_engine,0014_usage_ledger,0015_run_inputs",
                versions());
    }

    @Test
    void concurrentMigrationFromTwoIndependentConnectionsSerializesWithGetLock() throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Throwable>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    try (Connection conn = MysqlTestSupport.connect()) {
                        MysqlSchema.ensure(conn);
                        return null;
                    } catch (Throwable error) {
                        return error;
                    }
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (Future<Throwable> future : futures) {
                Throwable error = future.get(60, TimeUnit.SECONDS);
                if (error != null) {
                    throw new AssertionError("并发迁移失败", error);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(5L, MysqlTestSupport.queryLong("SELECT COUNT(*) FROM core_schema_versions"));
        assertEquals("0011_drop_cost_usage,0012_middleware_tables,0013_run_engine,0014_usage_ledger,0015_run_inputs",
                versions());
        assertTrue(MysqlTestSupport.tableExists("runs"));
    }

    @Test
    void coreStoreOutboxInsertIgnoreDoesNotThrow1062() throws Exception {
        Settings settings = MysqlTestSupport.settings();
        MysqlCoreStore store = new MysqlCoreStore(settings.checkpointer);
        CoreStore.OutboxEvent event = new CoreStore.OutboxEvent(
                "0123456789abcdef0123456789abcdef", "run.execute", "{\"run_id\":\"r1\"}",
                "pending", 0, System.currentTimeMillis() / 1000.0, null);
        store.insertOutboxEvent(event);
        store.insertOutboxEvent(event);
        store.insertOutboxEventIgnore(event);
        assertEquals(1, store.listPendingOutbox(10).size());
        assertEquals(1L, MysqlTestSupport.queryLong(
                "SELECT COUNT(*) FROM outbox_events WHERE event_id = ?", event.eventId()));
    }

    private static String versions() throws SQLException {
        try (Connection conn = MysqlTestSupport.connect();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT GROUP_CONCAT(id ORDER BY id) FROM core_schema_versions")) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static List<String> columnsOf(String table) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection conn = MysqlTestSupport.connect();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COLUMN_NAME FROM information_schema.COLUMNS"
                             + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?"
                             + " ORDER BY ORDINAL_POSITION")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        return out;
    }

    private static List<String> indexesOf(String table) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection conn = MysqlTestSupport.connect();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT DISTINCT INDEX_NAME FROM information_schema.STATISTICS"
                             + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        return out;
    }

    private static List<String> indexColumns(String table, String index) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection conn = MysqlTestSupport.connect();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COLUMN_NAME FROM information_schema.STATISTICS"
                             + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?"
                             + " AND INDEX_NAME = ? ORDER BY SEQ_IN_INDEX")) {
            ps.setString(1, table);
            ps.setString(2, index);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        return out;
    }
}
