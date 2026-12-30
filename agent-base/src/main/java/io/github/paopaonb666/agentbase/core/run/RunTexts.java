package io.github.paopaonb666.agentbase.core.run;

/** Run 字段文本工具：error_message 写入前按 Unicode 码点截断到 <=512 字符。 */
public final class RunTexts {

    public static final int ERROR_MESSAGE_MAX_CHARS = 512;

    private RunTexts() {
    }

    public static String truncate(String value, int maxCodePoints) {
        if (value == null) {
            return null;
        }
        if (maxCodePoints < 0) {
            throw new IllegalArgumentException("maxCodePoints 不能为负");
        }
        int count = value.codePointCount(0, value.length());
        if (count <= maxCodePoints) {
            return value;
        }
        int end = value.offsetByCodePoints(0, maxCodePoints);
        return value.substring(0, end);
    }

    public static String truncateErrorMessage(String value) {
        return truncate(value, ERROR_MESSAGE_MAX_CHARS);
    }
}
