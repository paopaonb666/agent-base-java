package io.github.paopaonb666.agentbase.entrypoints.logconsumer;

import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.extensions.logqueue.AmqpSupport;
import io.github.paopaonb666.agentbase.extensions.logqueue.LogQueueError;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Map;

/**
 * 日志外送队列的独立消费程序（ADR-015）。
 *
 * <p>从 RabbitMQ 取服务外送的日志，追加写 {@code logs/agent-base-YYYYMMDD.jsonl}
 * 并在终端打印。与服务进程完全解耦：消费程序停掉时日志在队列里积压，
 * 重启后继续消化。它只做"取一批 → 写盘 → 整批确认"，不解释日志内容，
 * 也不承载任何业务状态。
 *
 * <p>用法：
 * <pre>
 * java ... LogConsumerMain [--out ./logs] [--batch-size 100] [--once N] [--quiet]
 * </pre>
 * 连接参数读 {@code Settings().logQueue}——与服务的 {@code .env} 共用；不看
 * {@code enabled}，消费程序本来就独立于服务是否开启外送。
 */
public final class LogConsumerMain {

    public static final int DEFAULT_BATCH_SIZE = 100;
    public static final int DEFAULT_MAX_WRITE_FAILURES = LogConsumer.MAX_WRITE_FAILURES;

    @FunctionalInterface
    public interface SourceFactory {
        MessageSource create(Settings.LogQueueSettings settings, int batchSize);
    }

    private LogConsumerMain() {}

    public static void main(String[] args) {
        System.exit(run(args));
    }

    /** 命令入口；返回进程退出码（0 正常，2 配置错误，1 运行失败）。 */
    public static int run(String[] args) {
        return run(args, null, RabbitMqSource::new);
    }

    static int run(String[] args, Settings settingsOverride, SourceFactory sourceFactory) {
        Options options;
        try {
            options = parseArgs(args);
        } catch (UsageException e) {
            System.err.println(e.getMessage());
            return 2;
        }
        if (options.help) {
            System.out.println(usage());
            return 0;
        }
        Settings settings;
        try {
            settings = settingsOverride != null ? settingsOverride : Settings.load(Map.of());
        } catch (Settings.SettingsError e) {
            System.err.println("configuration error: " + e.getMessage());
            return 2;
        }
        Settings.LogQueueSettings lq = settings.logQueue;
        Path outDir = Path.of(options.out);
        try {
            Files.createDirectories(outDir);
        } catch (IOException e) {
            System.err.println("error: cannot create output directory " + outDir + ": " + e.getMessage());
            return 2;
        }
        // --once N 时不必预取整批：批大小收到 N 以内（多取的不会被确认，断开后由 broker 重投）。
        int batchSize = options.once == null ? options.batchSize : Math.min(options.batchSize, options.once);
        JsonlSink sink = new JsonlSink(outDir, lq.retentionDays);
        sink.cleanup(LocalDate.now());
        SourceFactory factory = sourceFactory == null ? RabbitMqSource::new : sourceFactory;
        MessageSource source;
        try {
            source = factory.create(lq, batchSize);
        } catch (LogQueueError e) {
            System.err.println("configuration error: " + e.getMessage());
            return 2;
        }
        LogConsumer consumer = new LogConsumer(source, sink, batchSize,
                options.quiet ? null : System.out::println,
                LogConsumer.FETCH_TIMEOUT_SECONDS, LogConsumer.RETRY_DELAY_SECONDS,
                null, options.maxWriteFailures);
        try {
            consumer.run(options.once);
        } catch (LogQueueError e) {
            System.err.println("configuration error: " + e.getMessage());
            return 2;
        } catch (InterruptedException e) {
            return 0;
        } catch (Exception e) {
            // 只报类型与 host:port——异常文本可能带连接细节，URL 里有凭据。
            System.err.println("error: log consumer stopped (" + e.getClass().getSimpleName()
                    + "); is RabbitMQ reachable at " + AmqpSupport.endpoint(lq)
                    + "? set LOG_QUEUE_URL to change the target");
            return 1;
        } finally {
            consumer.close();
        }
        return 0;
    }

    private static final class Options {
        String out = "./logs";
        int batchSize = DEFAULT_BATCH_SIZE;
        Integer once = null;
        int maxWriteFailures = DEFAULT_MAX_WRITE_FAILURES;
        boolean quiet = false;
        boolean help = false;
    }

    private static final class UsageException extends IllegalArgumentException {
        UsageException(String message) {
            super(message);
        }
    }

    private static Options parseArgs(String[] args) {
        Options options = new Options();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--out" -> options.out = requireValue(args, ++i, "--out");
                case "--batch-size" -> options.batchSize = positiveInt(requireValue(args, ++i, "--batch-size"), "--batch-size");
                case "--once" -> options.once = positiveInt(requireValue(args, ++i, "--once"), "--once");
                case "--max-write-failures" -> options.maxWriteFailures =
                        positiveInt(requireValue(args, ++i, "--max-write-failures"), "--max-write-failures");
                case "--quiet" -> options.quiet = true;
                case "--help", "-h" -> options.help = true;
                default -> throw new UsageException("unrecognized arguments: " + arg);
            }
        }
        return options;
    }

    private static String requireValue(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new UsageException("argument " + flag + ": expected one argument");
        }
        return args[index];
    }

    private static int positiveInt(String value, String flag) {
        int number;
        try {
            number = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new UsageException("argument " + flag + ": expected a positive integer, got '" + value + "'");
        }
        if (number < 1) {
            throw new UsageException("argument " + flag + ": expected a positive integer, got '" + value + "'");
        }
        return number;
    }

    private static String usage() {
        return """
                usage: agent-base-log-consumer [-h] [--out OUT] [--batch-size BATCH_SIZE]
                                              [--once N] [--max-write-failures N] [--quiet]

                Consume agent-base log records from RabbitMQ into JSONL files.

                options:
                  --out OUT              directory for agent-base-YYYYMMDD.jsonl (default ./logs)
                  --batch-size N         messages per batch; also the prefetch count (default 100)
                  --once N               exit after processing N messages
                  --max-write-failures N drop a message after N write failures (default 5)
                  --quiet                do not print each line
                """;
    }
}
