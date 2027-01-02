package io.github.paopaonb666.agentbase.core.storage;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SqlDialectTest {

    @Test
    void dialectsProduceExpectedUpsertAndPagination() {
        String mysql = MySqlDialect.INSTANCE.upsert("runs", new String[]{"run_id"},
                new String[]{"run_id", "status"});
        assertTrue(mysql.contains("ON DUPLICATE KEY UPDATE"));
        assertTrue(MySqlDialect.INSTANCE.limitOffset(10, 20).contains("OFFSET 20"));
        String pg = PostgresDialect.INSTANCE.upsert("runs", new String[]{"run_id"},
                new String[]{"run_id", "status"});
        assertTrue(pg.contains("ON CONFLICT (run_id) DO UPDATE SET status = EXCLUDED.status"));
        assertEquals("CURRENT_TIMESTAMP", PostgresDialect.INSTANCE.nowExpression());
        assertEquals("id BIGSERIAL PRIMARY KEY", PostgresDialect.INSTANCE.autoIncrementPrimaryKey("id"));
    }

    @Test
    void postgresTranslatesMysqlDdl() {
        String mysql = "CREATE TABLE IF NOT EXISTS `t` (`id` BIGINT NOT NULL AUTO_INCREMENT, "
                + "`content` LONGTEXT NOT NULL, KEY idx_x (id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4";
        String pg = PostgresDialect.INSTANCE.translateDdl(mysql);
        assertFalse(pg.contains("`"));
        assertFalse(pg.toUpperCase().contains("ENGINE=INNODB"));
        assertTrue(pg.contains("BIGSERIAL"));
        assertTrue(pg.contains("TEXT"));
    }

    @Test
    void migrationChecksumChangesWithDefinition() {
        SchemaMigrations.Migration a = new SchemaMigrations.Migration("001", "d", java.util.List.of("CREATE TABLE t (id INT)"));
        SchemaMigrations.Migration b = new SchemaMigrations.Migration("001", "d", java.util.List.of("CREATE TABLE t (id BIGINT)"));
        assertNotEquals(a.checksum(), b.checksum());
        assertEquals(a.checksum(), new SchemaMigrations.Migration("001", "d", java.util.List.of("CREATE TABLE t (id INT)")).checksum());
    }
}
