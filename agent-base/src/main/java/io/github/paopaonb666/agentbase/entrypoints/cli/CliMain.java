package io.github.paopaonb666.agentbase.entrypoints.cli;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;

import java.util.List;
import java.util.Scanner;
import java.util.Set;
import java.util.UUID;

import io.github.paopaonb666.agentbase.Version;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.ThreadId;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.graph.CompiledGraph;
import io.github.paopaonb666.agentbase.core.graph.GraphState;
import io.github.paopaonb666.agentbase.core.graph.RunConfig;
import io.github.paopaonb666.agentbase.extensions.Observability;

/**
 * 交互式 CLI 入口。
 *
 * <p>用法：
 * <pre>
 * java -jar agent-base.jar --message "你好"           # 单轮
 * java -jar agent-base.jar --module chat              # 交互式循环
 * java -jar agent-base.jar --module supervisor        # 多 Agent 会话
 * java -jar agent-base.jar --thread-id &lt;id&gt;           # 恢复一次对话
 * java -jar agent-base.jar --version
 * </pre>
 *
 * <p>对话状态：每个会话都在一个 thread_id 下运行，checkpointer 按
 * thread 持久化历史。传入 --thread-id 可恢复之前的对话——使用 mysql
 * 后端时，进程重启后依然存在。每一轮只发送<b>新</b>的消息；历史从
 * checkpointer 回放，CLI 从不重发。
 *
 * <p>可观测性：每个会话都在一个全新的 request_id 下运行；会话期间发出
 * 的所有日志都会带上它。对应 Python 侧 {@code entrypoints/cli.py}。
 */
public final class CliMain {

    private CliMain() {}

    public static void main(String[] args) {
        System.exit(runCli(args));
    }

    /** 解析参数并运行；返回进程退出码（对应 argparse + main）。 */
    public static int runCli(String[] argv) {
        if (argv.length > 0 && isMaintenanceCommand(argv[0])) {
            return runMaintenance(argv);
        }
        String module;
        String message;
        String threadId;
        try {
            String[] parsed = parseArgs(argv);
            module = parsed[0];
            message = parsed[1];
            threadId = parsed[2];
        } catch (IllegalArgumentException e) {
            // 参数解析错误对应 argparse 的 exit 2（缺值/非法形态），不裸抛。
            System.err.println("error: " + e.getMessage());
            return 2;
        }
        if (threadId != null) {
            try {
                // R2-06：--thread-id 含分隔符会造出 HTTP 不可达线程——启动前校验。
                new ThreadId(module, threadId);
            } catch (ThreadId.ThreadIdError e) {
                System.err.println("error: " + e.getMessage());
                return 2;
            }
        }
        for (int i = 0; i < argv.length; i++) {
            switch (argv[i]) {
                case "--server" -> {
                    // SSE 服务入口（对应 uvicorn agent_base.entrypoints.server:app）。
                    // 反射加载避免 CLI 编译期依赖 Spring 装配类。
                    try {
                        Class<?> app = Class.forName(
                                "io.github.paopaonb666.agentbase.entrypoints.server.AgentBaseApplication");
                        org.springframework.boot.SpringApplication.run(app, argv);
                        return 0;
                    } catch (ClassNotFoundException e) {
                        System.err.println("error: server 模块不可用（" + e + "）");
                        return 1;
                    }
                }
                case "--version" -> {
                    System.out.println("agent-base " + Version.VERSION);
                    return 0;
                }
                case "--help", "-h" -> {
                    System.out.println("""
                            usage: agent-base [--module MODULE] [--message MESSAGE] \
                            [--thread-id ID] [--version]""");
                    return 0;
                }
                // 值型参数（--module/--message/-m/--thread-id）：parseArgs 已取
                // 值，这里连同其值一起跳过。审查 C-P0 回归锁：#295 重构曾在
                // 本 switch 丢失这些 case——文档化主用法（--message 单轮）落
                // default「未知参数」退 2，测试盲区（只测缺值路径）未抓到。
                case "--module", "--message", "-m", "--thread-id" -> i++;
                default -> {
                    System.err.println("error: 未知参数 " + argv[i]);
                    return 2;
                }
            }
        }
        try {
            return run(module, message, threadId);
        } catch (io.github.paopaonb666.agentbase.core.config.Settings.SettingsError exc) {
            System.err.println("configuration error: " + exc.getMessage());
            return 2;
        } catch (AgentRuntime.UnknownModuleError exc) {
            // 只接住"模块不存在"；图内部真正的键缺失不该被吞成这条文案。
            System.err.println("error: " + exc.getMessage());
            return 2;
        } catch (Exception exc) {
            // 入口以一条消息失败，而不是堆栈转储（会话日志已经携带
            // request_id 可供调试）。
            System.err.println("error: " + exc.getMessage());
            return 1;
        }
    }

    private static boolean isMaintenanceCommand(String arg) {
        return "migrate".equals(arg) || "verify-schema".equals(arg)
                || "backup-verify".equals(arg) || "restore-verify".equals(arg);
    }

    /** 运维子命令：migrate [--check] / verify-schema / backup-verify --file / restore-verify --file。 */
    static int runMaintenance(String[] argv) {
        String command = argv[0];
        String file = null;
        boolean check = false;
        for (int i = 1; i < argv.length; i++) {
            if ("--check".equals(argv[i])) {
                check = true;
            } else if ("--file".equals(argv[i]) && i + 1 < argv.length) {
                file = argv[++i];
            } else {
                System.err.println("error: 未知参数 " + argv[i]);
                return 2;
            }
        }
        try {
            return switch (command) {
                case "migrate" -> maintenanceMigrate(check);
                case "verify-schema" -> maintenanceVerifySchema();
                case "backup-verify" -> maintenanceBackupVerify(file, false);
                case "restore-verify" -> maintenanceBackupVerify(file, true);
                default -> 2;
            };
        } catch (Settings.SettingsError e) {
            System.err.println("configuration error: " + e.getMessage());
            return 2;
        } catch (Exception e) {
            System.err.println("error: " + e.getMessage());
            return 1;
        }
    }

    private static java.sql.Connection openMysql(Settings settings) throws Exception {
        if (!"mysql".equals(settings.checkpointer.backend)) {
            throw new IllegalStateException("当前 CHECKPOINTER_BACKEND=" + settings.checkpointer.backend
                    + "，维护命令仅支持 mysql 后端");
        }
        io.github.paopaonb666.agentbase.core.storage.MySqlPools.configure(settings);
        var cp = settings.checkpointer;
        String url = io.github.paopaonb666.agentbase.core.storage.MySqlPools.jdbcUrl(
                cp.mysqlHost, cp.mysqlPort, cp.mysqlDatabase);
        return io.github.paopaonb666.agentbase.core.storage.MySqlPools
                .pool(url, cp.mysqlUser, cp.mysqlPassword.value()).getConnection();
    }

    private static int maintenanceMigrate(boolean check) throws Exception {
        Settings settings = Settings.load(java.util.Map.of());
        try (java.sql.Connection conn = openMysql(settings)) {
            if (check) {
                var pending = io.github.paopaonb666.agentbase.core.storage.MysqlSchema.pendingCoreMigrations(conn);
                System.out.println("pending_core_migrations=" + pending);
                return pending.isEmpty() ? 0 : 1;
            }
            io.github.paopaonb666.agentbase.core.storage.MysqlSchema.ensure(conn);
            var applied = io.github.paopaonb666.agentbase.core.storage.MysqlSchema.appliedCoreMigrations(conn);
            System.out.println("applied_core_migrations=" + applied.size() + " " + applied);
            return 0;
        }
    }

    private static int maintenanceVerifySchema() throws Exception {
        Settings settings = Settings.load(java.util.Map.of());
        try (java.sql.Connection conn = openMysql(settings)) {
            var pending = io.github.paopaonb666.agentbase.core.storage.MysqlSchema.pendingCoreMigrations(conn);
            var missing = io.github.paopaonb666.agentbase.core.storage.MysqlSchema.missingCoreTables(conn);
            System.out.println("pending_core_migrations=" + pending);
            System.out.println("missing_core_tables=" + missing);
            return pending.isEmpty() && missing.isEmpty() ? 0 : 1;
        }
    }

    private static int maintenanceBackupVerify(String file, boolean restoreMode) throws Exception {
        if (file == null || file.isBlank()) {
            System.err.println("error: " + (restoreMode ? "restore-verify" : "backup-verify") + " 需要 --file <path>");
            return 2;
        }
        java.nio.file.Path path = java.nio.file.Path.of(file);
        if (!java.nio.file.Files.isRegularFile(path)) {
            System.err.println("error: 备份文件不存在: " + file);
            return 1;
        }
        long bytes = 0;
        boolean hasCreateTable = false;
        boolean hasInsert = false;
        StringBuilder sample = new StringBuilder();
        try (java.io.InputStream in = java.nio.file.Files.newInputStream(path);
             java.util.zip.GZIPInputStream gz = new java.util.zip.GZIPInputStream(in)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = gz.read(buf)) >= 0) {
                bytes += n;
                if (sample.length() < 4_000_000) {
                    sample.append(new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8));
                }
            }
        }
        String text = sample.toString();
        hasCreateTable = text.toUpperCase().contains("CREATE TABLE");
        hasInsert = text.toUpperCase().contains("INSERT INTO");
        boolean ok = bytes > 0 && hasCreateTable;
        if (restoreMode) {
            boolean core = text.contains("thread_index") && text.contains("runs") && text.contains("usage_records");
            System.out.println("restore_verify file=" + file + " bytes=" + bytes
                    + " create_table=" + hasCreateTable + " insert=" + hasInsert + " core_tables=" + core);
            return ok && core ? 0 : 1;
        }
        System.out.println("backup_verify file=" + file + " bytes=" + bytes
                + " create_table=" + hasCreateTable + " insert=" + hasInsert);
        return ok ? 0 : 1;
    }

    /** 解析 --module/--message/--thread-id；返回 [module, message, threadId]。 */
    private static String[] parseArgs(String[] argv) {
        String module = "chat";
        String message = null;
        String threadId = null;
        for (int i = 0; i < argv.length; i++) {
            switch (argv[i]) {
                case "--module" -> module = requireValue(argv, ++i, "--module");
                case "--message", "-m" -> message = requireValue(argv, ++i, "--message");
                case "--thread-id" -> threadId = requireValue(argv, ++i, "--thread-id");
                default -> { /* 立即返回型参数（--server/--version/--help）在调用方处理 */ }
            }
        }
        return new String[]{module, message, threadId};
    }

    private static String requireValue(String[] argv, int index, String flag) {
        if (index >= argv.length) {
            throw new IllegalArgumentException(flag + " 需要一个值");
        }
        return argv[index];
    }

    private static int run(String module, String message, String threadIdArg) {
        Settings settings = Settings.load(java.util.Map.of());
        AgentRuntime runtime = AgentRuntime.create(settings);
        try {
            Observability.setupLogging(settings.observability.logJson,
                    runtime.logQueue() == null ? null : runtime.logQueue().appender());
            Observability.logTracingConfig(settings);
            String threadId = threadIdArg != null ? threadIdArg
                    : UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            final int[] exit = {0};
            Observability.withRequestId(null, () -> {
                org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(CliMain.class);
                logger.info("cli: start module={} thread_id={}", module, threadId);
                try {
                    if (message != null) {
                        oneShot(runtime, module, threadId, message);
                    } else {
                        interactive(runtime, module, threadId);
                    }
                } finally {
                    // 始终关闭 trace——即便 LLM 调用爆炸了——这样一次会话在
                    // 同一个 request_id 下就有一个确定的结束标记。
                    logger.info("cli: done request_id={}", Observability.requestId());
                }
            });
            return exit[0];
        } finally {
            try {
                runtime.close();
            } catch (Exception ignored) {
                // 任何退出路径都要尝试释放 checkpointer 连接。
            }
        }
    }

    /** 发送一轮用户消息；其余历史由 checkpointer 回放。 */
    static GraphState invoke(AgentRuntime runtime, String moduleName, String threadId, String text) {
        CompiledGraph graph = runtime.graph(moduleName);
        // thread id 按模块划分命名空间：不同的图共用一个 checkpointer。
        RunConfig config = new RunConfig(moduleName + ":" + threadId, "default",
                runtime.settings().agentRecursionLimit);
        return graph.invoke(new GraphState(List.of(new UserMessage(text)), java.util.Map.of()), config);
    }

    /** 面向人类的回复：最后一条 assistant 消息（如果有的话）。 */
    static String reply(List<ChatMessage> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof AiMessage ai && ai.text() != null && !ai.text().isEmpty()) {
                return ai.text();
            }
        }
        return "";
    }

    private static void oneShot(AgentRuntime runtime, String module, String threadId, String text) {
        List<ChatMessage> updated = invoke(runtime, module, threadId, text).messages();
        String reply = reply(updated);
        if (!reply.isEmpty()) {
            System.out.println(reply);
        }
        System.err.println("[thread_id: " + threadId + "]");
    }

    private static void interactive(AgentRuntime runtime, String module, String threadId) {
        System.out.println("agent-base [" + module + "] — type a message; Ctrl+C or 'quit' to exit");
        System.out.println("thread_id: " + threadId + " (pass --thread-id " + threadId + " to resume)");
        Scanner scanner = new Scanner(System.in, java.nio.charset.StandardCharsets.UTF_8);
        Set<String> quitWords = Set.of("quit", "exit");
        while (true) {
            System.out.print("you> ");
            if (!scanner.hasNextLine()) {
                System.out.println();
                return;
            }
            String text = scanner.nextLine().strip();
            if (text.isEmpty()) {
                continue;
            }
            if (quitWords.contains(text.toLowerCase(java.util.Locale.ROOT))) {
                return;
            }
            String reply = reply(invoke(runtime, module, threadId, text).messages());
            if (!reply.isEmpty()) {
                System.out.println("agent> " + reply);
            }
        }
    }
}
