package io.github.paopaonb666.agentbase.core.run;

import io.github.paopaonb666.agentbase.core.config.Settings;

/** 按 checkpointer 后端装配 RunStore（memory / mysql）；未知后端返回 null。 */
public final class RunStores {

    private RunStores() {
    }

    public static RunStore build(Settings settings) {
        if (settings == null) {
            return null;
        }
        return switch (settings.checkpointer.backend) {
            case "memory" -> new MemoryRunStore();
            case "mysql" -> new MysqlRunStore(settings.checkpointer);
            default -> null;
        };
    }
}
