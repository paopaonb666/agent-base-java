package io.github.paopaonb666.agentbase.core.graph;

import io.github.paopaonb666.agentbase.core.config.Settings;

/**
 * 对话状态装配：按 {@code CHECKPOINTER_BACKEND} 构建 checkpointer（对应
 * Python 侧 {@code extensions/memory.py} 的 {@code build_checkpointer}）。
 *
 * <p>后端：{@code memory}（零依赖，仅进程内）/ {@code mysql}（默认，
 * MySQL 持久化；ADR-016 起 sqlite 后端已移除）。未知后端抛
 * {@link Settings.SettingsError}，文案与 Python 保持一致。
 *
 * <p>mysql 后端在构造期完成建连与建表（对应 Python 侧构建期的
 * {@code connect + saver.setup()}）：坏配置在启动时快速失败，而不是会话
 * 中途以原始的 SQLException 爆出。MySQL 长驻连接的 keepalive 概念在
 * Java 侧不适用——{@link MysqlCheckpointer} 用每操作短连接，见其类注释。
 */
public final class CheckpointerFactory {

    private CheckpointerFactory() {}

    /** 装配由 {@code settings.checkpointer.backend} 选定的 checkpointer。 */
    public static Checkpointer build(Settings settings) {
        String backend = settings.checkpointer.backend;
        return switch (backend) {
            case "memory" -> new InMemoryCheckpointer();
            case "mysql" -> buildMysql(settings.checkpointer);
            default -> throw new Settings.SettingsError(
                    "unknown CHECKPOINTER_BACKEND '%s'".formatted(backend));
        };
    }

    private static Checkpointer buildMysql(Settings.CheckpointerSettings s) {
        MysqlCheckpointer checkpointer = new MysqlCheckpointer(s);
        checkpointer.init(); // 建连 + 建表：启动期失败快速失败（对应 saver.setup()）
        return checkpointer;
    }
}
