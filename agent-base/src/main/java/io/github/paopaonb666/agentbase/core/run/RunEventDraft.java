package io.github.paopaonb666.agentbase.core.run;

/** 待写入 run_events 的事件草稿（eventType 为 SSE 事件类型，eventJson 与 SSE data 同字节）。 */
public record RunEventDraft(String eventType, String eventJson) {

    public RunEventDraft {
        if (eventType == null || eventType.isEmpty()) {
            throw new IllegalArgumentException("eventType 不能为空");
        }
        if (eventType.length() > 16) {
            throw new IllegalArgumentException("eventType 超过 VARCHAR(16): " + eventType);
        }
        if (eventJson == null) {
            throw new IllegalArgumentException("eventJson 不能为空");
        }
    }
}
