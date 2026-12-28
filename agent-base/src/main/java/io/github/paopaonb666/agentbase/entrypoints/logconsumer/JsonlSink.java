package io.github.paopaonb666.agentbase.entrypoints.logconsumer;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.stream.Stream;

/**
 * 按本地日期追加写 {@code <out>/agent-base-YYYYMMDD.jsonl}（UTF-8），
 * 写完 flush。孤立代理字符转义为 JSON unicode 转义（反斜杠 u + 4 位十六进制），落盘不因个别字符失败。
 */
public final class JsonlSink implements LogSink {

    private static final DateTimeFormatter DAY_FORMAT = DateTimeFormatter.BASIC_ISO_DATE;

    private final Path dir;
    private final int retentionDays;
    private String lastCleanupDay;

    public JsonlSink(Path outDir, int retentionDays) {
        this.dir = outDir;
        this.retentionDays = Math.max(0, retentionDays);
    }

    public JsonlSink(Path outDir) {
        this(outDir, 0);
    }

    public Path directory() {
        return dir;
    }

    /** 某个日期对应的文件路径（缺省今天）。 */
    public Path pathFor(LocalDate day) {
        LocalDate target = day == null ? LocalDate.now() : day;
        return dir.resolve("agent-base-" + target.format(DAY_FORMAT) + ".jsonl");
    }

    public Path pathFor() {
        return pathFor(LocalDate.now());
    }

    /** 删除超过保留天数的日志文件（WP3 条目 73）；返回删除数。 */
    public int cleanup(LocalDate now) {
        if (retentionDays <= 0 || !Files.isDirectory(dir)) {
            return 0;
        }
        LocalDate today = now == null ? LocalDate.now() : now;
        LocalDate cutoff = today.minusDays(retentionDays);
        int removed = 0;
        try (Stream<Path> paths = Files.list(dir)) {
            for (Path path : paths.toList()) {
                String name = path.getFileName().toString();
                if (!name.startsWith("agent-base-") || !name.endsWith(".jsonl")) {
                    continue;
                }
                String dateText = name.substring("agent-base-".length(), name.length() - ".jsonl".length());
                LocalDate fileDay;
                try {
                    fileDay = LocalDate.parse(dateText, DAY_FORMAT);
                } catch (DateTimeParseException e) {
                    continue;
                }
                if (fileDay.isBefore(cutoff)) {
                    try {
                        Files.deleteIfExists(path);
                        removed++;
                    } catch (IOException ignored) {
                        // 单个文件删除失败不影响其余清理。
                    }
                }
            }
        } catch (IOException ignored) {
            return removed;
        }
        return removed;
    }

    public int cleanup() {
        return cleanup(LocalDate.now());
    }

    @Override
    public void write(List<String> lines) throws IOException {
        LocalDate today = LocalDate.now();
        String todayText = today.format(DAY_FORMAT);
        if (retentionDays > 0 && !todayText.equals(lastCleanupDay)) {
            cleanup(today);
            lastCleanupDay = todayText;
        }
        Path path = pathFor(today);
        try (BufferedWriter writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE)) {
            for (String line : lines) {
                writer.write(utf8Safe(stripTrailingNewlines(line)));
                writer.write('\n');
            }
            writer.flush();
        }
    }

    private static String stripTrailingNewlines(String line) {
        if (line == null) {
            return "";
        }
        int end = line.length();
        while (end > 0 && line.charAt(end - 1) == '\n') {
            end--;
        }
        return line.substring(0, end);
    }

    /** 孤立代理字符转义为 JSON 转义序列，保证 UTF-8 落盘不失败。 */
    static String utf8Safe(String value) {
        StringBuilder sb = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < value.length() && Character.isLowSurrogate(value.charAt(i + 1))) {
                    sb.append(c).append(value.charAt(++i));
                } else {
                    sb.append(String.format("\\u%04x", (int) c));
                }
            } else if (Character.isLowSurrogate(c)) {
                sb.append(String.format("\\u%04x", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
