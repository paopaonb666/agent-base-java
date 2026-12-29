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
        assertEquals(2, CoreStoreDdl.MYSQL_MIGRATIONS.size());
        assertEquals("0011_drop_cost_usage", CoreStoreDdl.MYSQL_MIGRATIONS.get(0).id());
        assertTrue(CoreStoreDdl.MYSQL_MIGRATIONS.get(0).statements().get(0)
                .contains("DROP TABLE IF EXISTS `cost_usage`"));
        assertEquals("0012_middleware_tables", CoreStoreDdl.MYSQL_MIGRATIONS.get(1).id());
        assertEquals(2, CoreStoreDdl.MYSQL_MIGRATIONS.get(1).statements().size());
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
