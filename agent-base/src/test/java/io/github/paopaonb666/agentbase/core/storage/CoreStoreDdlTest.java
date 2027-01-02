package io.github.paopaonb666.agentbase.core.storage;

import io.github.paopaonb666.agentbase.core.config.Settings;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MySQL 运行时自举 DDL 静态锁（对齐 Python 13c5048 / df17899）：
 * TIMESTAMP(6) 的默认值必须同精度 CURRENT_TIMESTAMP(6)（否则 1067），
 * plan_snapshots.cursor 是 MySQL 8.0.3+ 保留字必须反引号（否则 1064），
 * 连接串显式 useAffectedRows=false（FOUND_ROWS 口径）。
 */
class CoreStoreDdlTest {

    @Test
    void mysqlTimestampDefaultsMatchColumnPrecision() {
        for (String ddl : CoreStoreDdl.MYSQL_DDLS) {
            if (ddl.contains("TIMESTAMP(6)")) {
                assertTrue(ddl.contains("DEFAULT CURRENT_TIMESTAMP(6)"),
                        "TIMESTAMP(6) 必须配 CURRENT_TIMESTAMP(6)：" + ddl);
                assertFalse(ddl.contains("TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP,"),
                        "缺精度的默认值会触发 MySQL 1067：" + ddl);
            }
        }
    }

    @Test
    void planSnapshotsCursorIsQuotedInDdlAndDml() {
        assertTrue(CoreStoreDdl.MYSQL_PLAN_SNAPSHOTS.contains("`cursor` BIGINT"));
        assertTrue(AbstractSqlCoreStore.PLAN_SAVE_COLUMNS.contains("`cursor`"));
        assertTrue(AbstractSqlCoreStore.PLAN_SELECT_SQL.contains("`cursor`"));
        assertFalse(AbstractSqlCoreStore.PLAN_SELECT_SQL.contains("tasks_json, cursor,"));
    }

    @Test
    void mysqlDdlsIncludeMiddlewareTablesAndMigrations() {
        assertTrue(CoreStoreDdl.MYSQL_DDLS.contains(CoreStoreDdl.MYSQL_OUTBOX_EVENTS));
        assertTrue(CoreStoreDdl.MYSQL_DDLS.contains(CoreStoreDdl.MYSQL_TASK_IDEMPOTENCY));
        assertTrue(CoreStoreDdl.MYSQL_OUTBOX_EVENTS.contains("`event_id` VARCHAR(32)"));
        assertTrue(CoreStoreDdl.MYSQL_TASK_IDEMPOTENCY.contains("`task_id` VARCHAR(128)"));
        assertEquals(8, CoreStoreDdl.MYSQL_MIGRATIONS.size());
        assertEquals("0011_drop_cost_usage", CoreStoreDdl.MYSQL_MIGRATIONS.get(0).id());
        assertTrue(CoreStoreDdl.MYSQL_MIGRATIONS.get(0).statements().get(0)
                .contains("DROP TABLE IF EXISTS `cost_usage`"));
        assertEquals("0012_middleware_tables", CoreStoreDdl.MYSQL_MIGRATIONS.get(1).id());
        assertEquals(2, CoreStoreDdl.MYSQL_MIGRATIONS.get(1).statements().size());
        assertEquals("0013_run_engine", CoreStoreDdl.MYSQL_MIGRATIONS.get(2).id());
        assertEquals("0014_usage_ledger", CoreStoreDdl.MYSQL_MIGRATIONS.get(3).id());
        assertEquals("0015_run_inputs", CoreStoreDdl.MYSQL_MIGRATIONS.get(4).id());
        assertEquals("0016_governance_tables", CoreStoreDdl.MYSQL_MIGRATIONS.get(5).id());
        assertEquals("0017_tenant_agent_runs", CoreStoreDdl.MYSQL_MIGRATIONS.get(6).id());
        assertEquals("0018_tool_audit", CoreStoreDdl.MYSQL_MIGRATIONS.get(7).id());
    }

    @Test
    void runEngineMigrationsUseConditionalDdlAndCarryAllV3Columns() {
        SchemaMigrations.Migration runEngine = CoreStoreDdl.MYSQL_MIGRATIONS.get(2);
        SchemaMigrations.Migration usage = CoreStoreDdl.MYSQL_MIGRATIONS.get(3);
        long runSqlSteps = runEngine.steps().stream()
                .filter(SchemaMigrations.SqlStep.class::isInstance).count();
        assertEquals(5, runSqlSteps);
        assertTrue(runEngine.steps().stream().anyMatch(step -> step instanceof SchemaMigrations.EnsureColumn c
                && c.table().equals("outbox_events") && c.column().equals("available_at")));
        assertTrue(runEngine.steps().stream().anyMatch(step -> step instanceof SchemaMigrations.EnsureColumn c
                && c.table().equals("outbox_events") && c.column().equals("claimed_by")));
        assertTrue(runEngine.steps().stream().anyMatch(step -> step instanceof SchemaMigrations.EnsureColumn c
                && c.table().equals("outbox_events") && c.column().equals("claimed_at")));
        assertTrue(runEngine.steps().stream().anyMatch(step -> step instanceof SchemaMigrations.EnsureIndex i
                && i.table().equals("outbox_events") && i.index().equals("idx_outbox_available")));
        assertTrue(usage.steps().stream().anyMatch(step -> step instanceof SchemaMigrations.EnsureColumn c
                && c.table().equals("usage_records") && c.column().equals("attempt")));
        for (SchemaMigrations.Migration migration : java.util.List.of(runEngine, usage)) {
            for (SchemaMigrations.Step step : migration.steps()) {
                String ddl = switch (step) {
                    case SchemaMigrations.SqlStep s -> s.sql();
                    case SchemaMigrations.EnsureColumn c -> c.ddl();
                    case SchemaMigrations.EnsureIndex i -> i.ddl();
                };
                assertFalse(ddl.toUpperCase().contains("ADD COLUMN IF NOT EXISTS"), ddl);
                assertFalse(ddl.toUpperCase().contains("CREATE INDEX IF NOT EXISTS"), ddl);
            }
        }
        for (String column : java.util.List.of("dispatch_seq", "busy_retries", "queued_at",
                "events_pruned_before_seq", "finalizer_claim_token", "finalizer_claimed_at")) {
            assertTrue(CoreStoreDdl.MYSQL_RUNS.contains("`" + column + "`"), column);
        }
        for (String index : java.util.List.of("uk_runs_resume_of", "idx_runs_status_queued",
                "idx_runs_user_status", "idx_runs_user_created")) {
            assertTrue(CoreStoreDdl.MYSQL_RUNS.contains(index), index);
        }
        assertTrue(CoreStoreDdl.MYSQL_USAGE_RECORDS.contains("`attempt` INT NOT NULL DEFAULT 0"));
    }

    @Test
    void mysqlUrlUsesFoundRowsSemantics() {
        assertTrue(MySqlPools.jdbcUrl("h", 3306, "db").contains("useAffectedRows=false"));
    }

    @Test
    void mysqlCoreStoreTimestampConversionPreservesMicroseconds() {
        Settings settings = Settings.load(java.util.Map.of("ENV", "development"), null);
        MysqlCoreStore store = new MysqlCoreStore(settings.checkpointer);
        Object written = store.toSqlTs(1700000000.123456);
        assertTrue(written instanceof LocalDateTime, String.valueOf(written));
        assertEquals(1700000000.123456, store.fromSqlTs(written), 1e-6);
        java.sql.Timestamp ts = java.sql.Timestamp.valueOf("2023-11-15 06:13:20.123456");
        double expected = AbstractSqlCoreStore.toEpochSeconds(
                LocalDateTime.of(2023, 11, 15, 6, 13, 20, 123456000));
        assertEquals(expected, store.fromSqlTs(ts), 1e-6);
        assertEquals(AbstractSqlCoreStore.toEpochSeconds(
                        LocalDateTime.of(2023, 11, 15, 6, 13, 20)),
                store.fromSqlTs("2023-11-15 06:13:20"), 1e-9);
        double before = System.currentTimeMillis() / 1000.0;
        assertTrue(store.fromSqlTs("garbage") >= before);
    }
}
