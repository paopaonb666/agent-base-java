package io.github.paopaonb666.agentbase.core.run;

/** 非法状态迁移（正常路径不应出现；内部断言错误）。 */
public class RunStateError extends IllegalStateException {
    public RunStateError(String message) {
        super(message);
    }
}
