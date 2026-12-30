package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.config.Settings;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

/** RunStore 按 checkpointer 后端装配（W1）：memory/mysql/未知/空 settings。 */
class RunStoresTest {

    @Test
    void nullSettingsReturnsNull() {
        assertNull(RunStores.build(null));
    }

    @Test
    void memoryBackendBuildsMemoryRunStore() {
        Settings settings = Settings.load(Map.of(
                "ENV", "development",
                "CHECKPOINTER_BACKEND", "memory"), null);
        assertInstanceOf(MemoryRunStore.class, RunStores.build(settings));
    }

    @Test
    void mysqlBackendBuildsMysqlRunStore() {
        Settings settings = Settings.load(Map.of(
                "ENV", "development",
                "CHECKPOINTER_BACKEND", "mysql",
                "CHECKPOINTER_MYSQL_HOST", "127.0.0.1",
                "CHECKPOINTER_MYSQL_PORT", "3306",
                "CHECKPOINTER_MYSQL_USER", "root",
                "CHECKPOINTER_MYSQL_PASSWORD", "pw",
                "CHECKPOINTER_MYSQL_DATABASE", "agent_base_test"), null);
        assertInstanceOf(MysqlRunStore.class, RunStores.build(settings));
    }

    @Test
    void unknownBackendReturnsNull() {
        Settings settings = new Settings();
        settings.checkpointer.backend = "unknown-backend";
        assertNull(RunStores.build(settings));
    }
}
