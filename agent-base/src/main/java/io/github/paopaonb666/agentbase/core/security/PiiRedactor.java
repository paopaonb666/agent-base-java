package io.github.paopaonb666.agentbase.core.security;

import java.util.regex.Pattern;

/** 日志/审计/工具参数的 PII 脱敏器。 */
public final class PiiRedactor {

    public enum Mode { OFF, LOG, STRICT }

    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)(1[3-9]\\d{9}|\\+?[0-9]{1,3}[- ]?[0-9]{6,12})(?!\\d)");
    private static final Pattern ID_CARD = Pattern.compile("(?<!\\d)\\d{17}[\\dXx](?!\\d)");
    private static final Pattern SECRET = Pattern.compile("(?i)(api[_-]?key|token|secret|password)\\s*[:=]\\s*[^\\s,;]+");
    private static final Pattern JSON_SECRET = Pattern.compile(
            "(?i)(\"?(?:api[_-]?key|token|secret|password)\"?\\s*[:=]\\s*\"?)[^\"\\s,;}]+(\"?)");

    private final Mode mode;

    public PiiRedactor() {
        this(Mode.LOG);
    }

    public PiiRedactor(Mode mode) {
        this.mode = mode == null ? Mode.LOG : mode;
    }

    public static PiiRedactor fromMode(String mode) {
        if (mode == null || mode.isBlank()) {
            return new PiiRedactor(Mode.LOG);
        }
        return new PiiRedactor(Mode.valueOf(mode.trim().toUpperCase()));
    }

    public Mode mode() {
        return mode;
    }

    public String redact(String text) {
        if (text == null || mode == Mode.OFF) {
            return text;
        }
        String out = EMAIL.matcher(text).replaceAll("[email]");
        out = ID_CARD.matcher(out).replaceAll("[id]");
        out = PHONE.matcher(out).replaceAll("[phone]");
        out = JSON_SECRET.matcher(out).replaceAll("$1[redacted]$2");
        out = SECRET.matcher(out).replaceAll("$1=[redacted]");
        return out;
    }

    public String redactJson(String json) {
        return redact(json);
    }
}
