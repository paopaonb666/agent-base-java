package io.github.paopaonb666.agentbase.core.storage;

import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.zaxxer.hikari.HikariDataSource;

import io.github.paopaonb666.agentbase.core.config.Settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** WP2 条目 1/3/4/21：MySQL 池配置解析、池参数、探活与指标。 */
class MySqlPoolsConfigTest {

    @BeforeEach
    @AfterEach
    void cleanup() {
        MySqlPools.resetAllForTest();
    }

    @Test
    void resolvePoolSizeFollowsOverridePrecedence() {
        Settings defaults = new Settings();
        assertEquals(2, MySqlPools.resolvePoolSize(defaults, "core"));
        assertEquals(4, MySqlPools.resolvePoolSize(defaults, "toollog"));
        assertEquals(5, MySqlPools.resolvePoolSize(defaults, "memory"));
        assertEquals(2, MySqlPools.resolvePoolSize(defaults, "filestore"));
        assertEquals(2, MySqlPools.resolvePoolSize(defaults, "unknown"));
        assertEquals(13, MySqlPools.resolveSharedPoolSize(defaults));

        Settings sized = new Settings();
        sized.mysqlPool.size = 20;
        assertEquals(20, MySqlPools.resolvePoolSize(sized, "core"));
        assertEquals(20, MySqlPools.resolveSharedPoolSize(sized));

        sized.mysqlPool.coreSize = 6;
        sized.mysqlPool.memorySize = 8;
        assertEquals(6, MySqlPools.resolvePoolSize(sized, "core"));
        assertEquals(8, MySqlPools.resolvePoolSize(sized, "memory"));
        assertEquals(20, MySqlPools.resolvePoolSize(sized, "toollog"));

        Settings legacyMemory = new Settings();
        legacyMemory.memory.mysqlPoolSize = 9;
        assertEquals(9, MySqlPools.resolvePoolSize(legacyMemory, "memory"));
        assertEquals(2, MySqlPools.resolvePoolSize(legacyMemory, "core"));
    }

    @Test
    void configureAppliesPoolSizesAndTimeouts() {
        Settings s = new Settings();
        s.mysqlPool.size = 12;
        s.mysqlPool.minSize = 3;
        s.mysqlPool.acquireTimeoutSeconds = 2.5;
        s.mysqlPool.connectTimeoutSeconds = 3.5;
        s.checkpointer.mysqlHost = "127.0.0.1";
        s.checkpointer.mysqlPort = 3306;
        s.checkpointer.mysqlDatabase = "agent_base";
        s.checkpointer.mysqlUser = "app";
        s.checkpointer.mysqlPassword = io.github.paopaonb666.agentbase.core.config.Secret.of("pw");
        MySqlPools.configure(s);
        String url = MySqlPools.jdbcUrl("127.0.0.1", 3306, "agent_base");
        HikariDataSource ds = (HikariDataSource) MySqlPools.pool(url, "app", "pw");
        assertEquals(12, ds.getMaximumPoolSize());
        assertEquals(3, ds.getMinimumIdle());
        assertEquals(2500L, ds.getConnectionTimeout());
        assertEquals("3500", ds.getDataSourceProperties().getProperty("connectTimeout"));
        assertEquals("15000", ds.getDataSourceProperties().getProperty("socketTimeout"));
        assertTrue(MySqlPools.hasPool(s));
        assertFalse(MySqlPools.hasPool(new Settings()));
        MySqlPools.closeAll();
        assertFalse(MySqlPools.hasPool(s));
    }

    @Test
    void metricsSnapshotAndRenderExposePoolGauges() {
        Settings s = new Settings();
        s.mysqlPool.size = 4;
        MySqlPools.configure(s);
        String url = MySqlPools.jdbcUrl("127.0.0.1", 3306, "agent_base");
        MySqlPools.pool(url, "app", "pw");
        Map<String, Map<String, Long>> snapshot = MySqlPools.metricsSnapshot();
        assertEquals(1, snapshot.size());
        Map<String, Long> values = snapshot.values().iterator().next();
        assertEquals(4L, values.get("max"));
        assertNotNull(values.get("active"));
        String rendered = MySqlPools.renderMetrics();
        assertTrue(rendered.contains("mysql_pool_max{pool=\""), rendered);
        assertTrue(rendered.contains("} 4"), rendered);
        assertTrue(rendered.contains("mysql_pool_active{pool=\""), rendered);
    }

    @Test
    void probeReturnsErrorWhenDatabaseUnreachable() {
        Settings s = new Settings();
        s.checkpointer.mysqlHost = "127.0.0.1";
        s.checkpointer.mysqlPort = 1;
        s.checkpointer.mysqlUser = "app";
        s.checkpointer.mysqlPassword = io.github.paopaonb666.agentbase.core.config.Secret.of("pw");
        s.checkpointer.mysqlDatabase = "agent_base";
        s.mysqlPool.acquireTimeoutSeconds = 0.25;
        s.mysqlPool.connectTimeoutSeconds = 0.25;
        MySqlPools.configure(s);
        assertEquals("error", MySqlPools.probe(s));
    }

    @Test
    void renderMetricsEmptyWithoutPools() {
        assertEquals("", MySqlPools.renderMetrics());
        assertTrue(MySqlPools.metricsSnapshot().isEmpty());
        assertFalse(MySqlPools.hasPool(null));
    }
}
