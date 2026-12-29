package io.github.paopaonb666.agentbase.extensions.logqueue;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;

import java.net.InetAddress;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * 外送消息体：控制台 JSON 字段 + 来源字段 {@code host} / {@code pid}。
 * 截断在序列化之前做，产出恒为一行合法 JSON；孤立代理字符转义为
 * JSON unicode 转义（反斜杠 u + 4 位十六进制），保证 UTF-8 可编码（不会让一批永远发不出去）。
 */
public final class ShipFormatter {

    private ShipFormatter() {}

    /** message / exc_info 的截断上限（字符）：日志记录不是载荷通道。 */
    public static final int FIELD_MAX_CHARS = 65536;
    public static final String TRUNCATED_MARK = "…[truncated]";

    private static final DateTimeFormatter TS_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXX").withZone(ZoneId.systemDefault());
    private static final String HOST = resolveHost();
    private static final long PID = ProcessHandle.current().pid();

    public static String format(ILoggingEvent event) {
        String ts = TS_FORMAT.format(Instant.ofEpochMilli(event.getTimeStamp()));
        String level = event.getLevel() == null ? "INFO" : event.getLevel().toString();
        String logger = event.getLoggerName() == null ? "" : event.getLoggerName();
        String requestId = mdc(event, "request_id");
        String traceId = mdc(event, "trace_id");
        String threadId = mdc(event, "thread_id");
        String userId = mdc(event, "user_id");
        String message = truncate(event.getFormattedMessage());
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"ts\":\"").append(jsonEscape(ts)).append('"');
        sb.append(",\"level\":\"").append(jsonEscape(level)).append('"');
        sb.append(",\"logger\":\"").append(jsonEscape(logger)).append('"');
        sb.append(",\"request_id\":\"").append(jsonEscape(requestId)).append('"');
        sb.append(",\"trace_id\":\"").append(jsonEscape(traceId)).append('"');
        sb.append(",\"thread_id\":\"").append(jsonEscape(threadId)).append('"');
        sb.append(",\"user_id\":\"").append(jsonEscape(userId)).append('"');
        sb.append(",\"message\":\"").append(jsonEscape(message)).append('"');
        if (event.getThrowableProxy() != null) {
            String exc = truncate(ThrowableProxyUtil.asString(event.getThrowableProxy()));
            sb.append(",\"exc_info\":\"").append(jsonEscape(exc)).append('"');
        }
        sb.append(",\"host\":\"").append(jsonEscape(HOST)).append('"');
        sb.append(",\"pid\":").append(PID);
        sb.append('}');
        return sb.toString();
    }

    static String truncate(String value) {
        if (value == null) {
            return "";
        }
        if (value.length() <= FIELD_MAX_CHARS) {
            return value;
        }
        return value.substring(0, FIELD_MAX_CHARS) + TRUNCATED_MARK;
    }

    private static String mdc(ILoggingEvent event, String key) {
        String value = null;
        try {
            java.util.Map<String, String> map = event.getMDCPropertyMap();
            if (map != null) {
                value = map.get(key);
            }
        } catch (RuntimeException ignored) {
            // 合成事件（未启动 LoggerContext）没有 MDC adapter：按未设置处理。
        }
        return value == null || value.isEmpty() ? "-" : value;
    }

    static String jsonEscape(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < value.length() && Character.isLowSurrogate(value.charAt(i + 1))) {
                    sb.append(c).append(value.charAt(++i));
                } else {
                    sb.append(String.format("\\u%04x", (int) c));
                }
                continue;
            }
            if (Character.isLowSurrogate(c)) {
                sb.append(String.format("\\u%04x", (int) c));
                continue;
            }
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    private static String resolveHost() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "unknown";
        }
    }
}
