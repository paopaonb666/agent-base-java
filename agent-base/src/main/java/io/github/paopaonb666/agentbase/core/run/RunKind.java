package io.github.paopaonb666.agentbase.core.run;

import java.util.Locale;

/** Run 来源类型（v2 §2：invoke / continue / resume）。 */
public enum RunKind {
    INVOKE, CONTINUE, RESUME, SUBAGENT;

    public String wire() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static RunKind fromWire(String wire) {
        if (wire == null) {
            throw new IllegalArgumentException("run kind 不能为空");
        }
        try {
            return RunKind.valueOf(wire.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("未知 run kind: " + wire, e);
        }
    }
}
