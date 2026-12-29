package io.github.paopaonb666.agentbase.entrypoints.logconsumer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.paopaonb666.agentbase.extensions.logqueue.LogQueueError;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 消费循环：取一批 → 写盘 → 确认（ADR-015）。
 *
 * <p>持续模式下，首连、取消息、确认、以及重连本身，任一环节失败都退避后
 * 重来（1、2、4… 秒，封顶 30 秒）——broker 停机期间消费程序不退出，恢复
 * 后自动续上。{@code once} 是有界运行：出错直接抛。
 */
public final class LogConsumer {

    /** 每轮等首条消息的上限（秒）：到期返回空批，循环回去再看连接是否还活着。 */
    public static final double FETCH_TIMEOUT_SECONDS = 2.0;
    /** 写盘失败后重投的重试间隔（秒）。 */
    public static final double RETRY_DELAY_SECONDS = 1.0;
    /** 单条消息写盘失败的最大重投次数（WP3 条目 58）。 */
    public static final int MAX_WRITE_FAILURES = 5;
    /** 断线重连的退避上限（秒）：1、2、4… 封顶。 */
    public static final double RECONNECT_MAX_SECONDS = 30.0;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @FunctionalInterface
    public interface Sleeper {
        void sleep(double seconds) throws InterruptedException;
    }

    private final MessageSource source;
    private final LogSink sink;
    private final int batchSize;
    private final Consumer<String> printLine;
    private final double fetchTimeout;
    private final double retryDelay;
    private final Sleeper sleeper;
    private final int maxWriteFailures;
    private final Map<String, Integer> writeFailures = new HashMap<>();

    public LogConsumer(MessageSource source, LogSink sink, int batchSize, Consumer<String> printLine) {
        this(source, sink, batchSize, printLine, FETCH_TIMEOUT_SECONDS, RETRY_DELAY_SECONDS,
                seconds -> Thread.sleep((long) (seconds * 1000)), MAX_WRITE_FAILURES);
    }

    public LogConsumer(MessageSource source, LogSink sink, int batchSize, Consumer<String> printLine,
                       double fetchTimeout, double retryDelay, Sleeper sleeper, int maxWriteFailures) {
        this.source = source;
        this.sink = sink;
        this.batchSize = batchSize;
        this.printLine = printLine;
        this.fetchTimeout = fetchTimeout;
        this.retryDelay = retryDelay;
        this.sleeper = sleeper == null
                ? seconds -> Thread.sleep((long) (seconds * 1000)) : sleeper;
        this.maxWriteFailures = Math.max(1, maxWriteFailures);
    }

    private static String messageKey(Message message) {
        if (message.messageId() != null && !message.messageId().isEmpty()) {
            return message.messageId();
        }
        return sha256Hex(message.body() == null ? "" : message.body());
    }

    private static String sha256Hex(String body) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(body.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** 消费循环，返回已确认的条数；{@code once} 给定时处理满 N 条即返回。 */
    public int run(Integer once) throws Exception {
        int processed = 0;
        double backoff = 1.0;
        boolean opened = false;
        while (true) {
            try {
                if (!opened) {
                    source.open();
                    opened = true;
                }
                if (once != null && processed >= once) {
                    return processed;
                }
                List<Message> messages = source.fetch(fetchTimeout);
                backoff = 1.0;
                if (messages == null || messages.isEmpty()) {
                    continue;
                }
                int limit = once == null ? messages.size() : Math.min(once - processed, messages.size());
                String outcome = handle(messages.subList(0, limit));
                if ("acked".equals(outcome) || "dropped".equals(outcome)) {
                    processed += limit;
                } else {
                    sleeper.sleep(retryDelay);
                }
            } catch (InterruptedException e) {
                // 线程被中断（Ctrl+C / 关停）：原样抛给入口，由入口转成正常退出。
                throw e;
            } catch (LogQueueError e) {
                // 配置类错误：重试没有意义，任何模式下都直接抛给入口。
                throw e;
            } catch (Exception e) {
                if (once != null) {
                    throw e;
                }
                String state = !opened ? "cannot connect" : "connection lost";
                System.err.println("log-consumer: " + state + " (" + e.getClass().getSimpleName()
                        + "); retrying in " + String.format(Locale.ROOT, "%.0f", backoff) + "s");
                sleeper.sleep(backoff);
                backoff = Math.min(backoff * 2, RECONNECT_MAX_SECONDS);
                close();
                opened = false;
            }
        }
    }

    /** 一批的完整处理；返回 {@code "acked"} / {@code "requeued"} / {@code "dropped"}。 */
    String handle(List<Message> messages) throws Exception {
        List<String> lines = new ArrayList<>(messages.size());
        for (Message message : messages) {
            lines.add(message.body());
        }
        try {
            sink.write(lines);
        } catch (IOException e) {
            // 只有写盘失败才重新投递；单条消息连续失败超过上限后丢弃并告警
            // （WP3 条目 58：磁盘满时避免无限 requeue 死循环）。
            for (Message message : messages) {
                String key = messageKey(message);
                writeFailures.merge(key, 1, Integer::sum);
            }
            List<Message> exhausted = new ArrayList<>();
            List<Message> retry = new ArrayList<>();
            Set<String> exhaustedKeys = new HashSet<>();
            for (Message message : messages) {
                String key = messageKey(message);
                if (writeFailures.getOrDefault(key, 0) >= maxWriteFailures) {
                    exhausted.add(message);
                    exhaustedKeys.add(key);
                } else {
                    retry.add(message);
                }
            }
            if (!exhausted.isEmpty()) {
                source.ack(exhausted);
                for (Message message : exhausted) {
                    writeFailures.remove(messageKey(message));
                }
                System.err.println("log-consumer: write failed (" + e.getMessage() + "); dropped "
                        + exhausted.size() + " message(s) after " + maxWriteFailures + " attempts");
            }
            if (!retry.isEmpty()) {
                source.nack(retry);
                System.err.println("log-consumer: write failed (" + e.getMessage() + "); requeued "
                        + retry.size() + " message(s)");
                return "requeued";
            }
            return "dropped";
        }
        for (Message message : messages) {
            writeFailures.remove(messageKey(message));
        }
        source.ack(messages);
        if (printLine != null) {
            for (String line : lines) {
                printLine.accept(formatLine(line));
            }
        }
        return "acked";
    }

    /** 关闭来源；幂等，不抛。 */
    public void close() {
        try {
            source.close();
        } catch (Exception ignored) {
            // 关闭是尽力而为。
        }
    }

    /** 终端行：{@code 时间 级别 [request_id] logger: 消息}；解析不了就打印原文。 */
    public static String formatLine(String line) {
        try {
            JsonNode payload = MAPPER.readTree(line);
            if (payload == null || !payload.isObject()) {
                return line;
            }
            for (String field : new String[]{"ts", "level", "request_id", "logger", "message"}) {
                if (!payload.has(field) || payload.get(field).isNull()) {
                    return line;
                }
            }
            return payload.get("ts").asText() + " " + payload.get("level").asText()
                    + " [" + payload.get("request_id").asText() + "] "
                    + payload.get("logger").asText() + ": " + payload.get("message").asText();
        } catch (Exception e) {
            return line;
        }
    }
}
