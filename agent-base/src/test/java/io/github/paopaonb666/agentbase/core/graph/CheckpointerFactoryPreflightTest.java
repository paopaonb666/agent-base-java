package io.github.paopaonb666.agentbase.core.graph;

import io.github.paopaonb666.agentbase.core.config.Settings;
import org.junit.jupiter.api.Test;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A-#305 CheckpointerFactory 预检测试：memory / 未知后端的装配分支；
 * mysql 无活体服务器，启动自检的快速失败语义由「坏 host 建连失败」间接
 * 锁定。ADR-016 起 sqlite 后端已移除（Settings 层报迁移指引）。
 */
class CheckpointerFactoryPreflightTest {

    @Test
    void memoryBackendBuildsInMemoryCheckpointer() {
        Settings settings = Settings.load(Map.of("ENV", "development",
                "CHECKPOINTER_BACKEND", "memory"), null);
        assertInstanceOf(InMemoryCheckpointer.class, CheckpointerFactory.build(settings));
    }

    @Test
    void unknownBackendFailsFastWithReadableError() {
        // 合法值集合校验在 Settings 层（#103 前例）；工厂层的 default 分支
        // 防御未知值（反射/手工构造绕过校验时仍可读报错）。
        Settings settings = Settings.load(Map.of("ENV", "development",
                "CHECKPOINTER_BACKEND", "memory"), null);
        Settings.CheckpointerSettings bad = settings.checkpointer;
        String original = bad.backend;
        bad.backend = "oracle";
        Settings.SettingsError error = assertThrows(Settings.SettingsError.class,
                () -> CheckpointerFactory.build(settings));
        assertTrue(error.getMessage().contains("oracle"), error.getMessage());
        bad.backend = original;
    }

    @Test
    void mysqlBackendFailsFastAtStartupWithoutLiveServer() {
        // mysql 启动自检（init 建连+建表）：无活体服务器 → 快速失败（启动
        // 期 IllegalStateException，不等到会话中途）。逻辑审形态——无 MySQL
        // 活体（与 MySqlPools 系同口径）。
        Settings settings = Settings.load(Map.of("ENV", "development",
                "CHECKPOINTER_BACKEND", "mysql",
                "CHECKPOINTER_MYSQL_HOST", "127.0.0.1",
                "CHECKPOINTER_MYSQL_PORT", "1"), null);
        assertThrows(IllegalStateException.class, () -> CheckpointerFactory.build(settings));
    }
}
