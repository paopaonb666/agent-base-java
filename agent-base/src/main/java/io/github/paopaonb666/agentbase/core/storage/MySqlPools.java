package io.github.paopaonb666.agentbase.core.storage;

import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;

import io.github.paopaonb666.agentbase.core.config.Settings;

/**
 * MySQL 连接池单例注册表（#161/旧 #97 + WP2 条目 1/3/4/21）：对话状态
 * checkpointer、基座 core store、记忆 store、工具审计日志、上传文件 store
 * 共享同一批池——池按 (url, user, password) 三元组键复用（A-5/审查 P2-5：
 * 密码在键内）；池体懒启动（首次 getConnection 才建连），进程退出钩子统一
 * 关闭。
 *
 * <p>WP2 配置化：{@link #configure(Settings)} 注入 {@code MYSQL_POOL_*} 配置，
 * 池大小解析优先级：组件级覆盖 &gt; {@code MYSQL_POOL_SIZE} &gt; 组件既有默认
 * （core 2 / toollog 4 / memory 5 / filestore 2）。共享池上限 = 显式
 * {@code MYSQL_POOL_SIZE}，否则各组件解析值之和。连接参数显式
 * {@code charset=utf8mb4}（URL 内）与 {@code connectTimeout}（数据源属性）。
 */
public final class MySqlPools {

    /** 各组件既有默认池大小（MYSQL_POOL_SIZE=0 且无组件级覆盖时沿用）。 */
    public static final Map<String, Integer> DEFAULT_POOL_SIZES = Map.of(
            "core", 2, "toollog", 4, "memory", 5, "filestore", 2);

    private static final ConcurrentHashMap<String, HikariDataSource> POOLS = new ConcurrentHashMap<>();
    /** 瞬时错误码（WP2 条目 22）：死锁 / 锁等待超时 / 连接断开。 */
    private static final Set<Integer> RETRYABLE_MYSQL_ERRNOS = Set.of(1213, 1205, 2006, 2013);
    /** 写路径只重试死锁/锁等待（事务未提交，重试安全）。 */
    private static final Set<Integer> WRITE_RETRYABLE_MYSQL_ERRNOS = Set.of(1213, 1205);
    /** W5：JDBC socketTimeout（毫秒）——半开连接 15s 内失败，防读挂死。 */
    public static final int SOCKET_TIMEOUT_MS = 15_000;
    private static final int RETRY_ATTEMPTS = 3;
    private static final long RETRY_BASE_DELAY_MILLIS = 50L;
    private static volatile Settings configuredSettings;

    /** 优雅停机门（W6）：持有者关闭前，JVM 关池 hook 必须等待（避免与 drain 抢连接）。 */
    public static final class ShutdownGate implements AutoCloseable {
        private final java.util.concurrent.CountDownLatch done =
                new java.util.concurrent.CountDownLatch(1);

        @Override
        public void close() {
            done.countDown();
            GRACEFUL_GATES.remove(this);
        }

        boolean await(long millis) throws InterruptedException {
            return done.await(Math.max(0, millis), java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }

    private static final java.util.List<ShutdownGate> GRACEFUL_GATES =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            // JVM 并行执行所有 shutdown hook：worker drain / Spring 关上下文
            // 仍需用连接，先等已登记的优雅停机门关闭（上限 40s，覆盖 25s drain），
            // 再兜底关闭剩余池。
            long deadline = System.nanoTime() + 40_000_000_000L;
            for (ShutdownGate gate : GRACEFUL_GATES) {
                long remainMs = (deadline - System.nanoTime()) / 1_000_000L;
                if (remainMs <= 0) {
                    break;
                }
                try {
                    gate.await(remainMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            closeAll();
        }, "mysql-pools-close"));
    }

    /** 登记一个优雅停机门；持有者在完成 drain/关闭后必须 close（幂等）。 */
    public static ShutdownGate expectGracefulShutdown() {
        ShutdownGate gate = new ShutdownGate();
        GRACEFUL_GATES.add(gate);
        return gate;
    }

    private MySqlPools() {}

    /** 注入配置（AgentRuntime.create 装配期调用；null 恢复默认）。 */
    public static void configure(Settings settings) {
        configuredSettings = settings;
    }

    /** 测试清理：关闭并移除全部池（不触碰全局配置）。 */
    static void resetForTest() {
        closeAll();
    }

    /** 优雅关闭全部已建池（AgentRuntime.close 末尾调用；幂等）。 */
    public static void closeAll() {
        POOLS.values().forEach(ds -> {
            try {
                ds.close();
            } catch (RuntimeException ignored) {
                // 关闭异常不阻断其余池释放。
            }
        });
        POOLS.clear();
    }

    /** 测试清理：恢复默认配置并关闭池。 */
    static void resetAllForTest() {
        configuredSettings = null;
        resetForTest();
    }

    /**
     * 池键（A-5/审查 P2-5 抽出可测）：url|user|password 三元组。密码在键
     * 内，同库同账号不同密码互不串池。
     */
    static String poolKey(String url, String user, String password) {
        return url + "|" + user + "|" + password;
    }

    /**
     * 规范 JDBC URL 单源（A-5/审查 P2-5）：连接参数串（utf8 编码 +
     * allowPublicKeyRetrieval + 关 SSL + FOUND_ROWS 口径）与 checkpointer/
     * core store/记忆 store 的既有串逐字节一致。
     */
    public static String jdbcUrl(String host, int port, String database) {
        return ("jdbc:mysql://%s:%d/%s?useUnicode=true&characterEncoding=utf8"
                + "&allowPublicKeyRetrieval=true&useSSL=false&useAffectedRows=false")
                .formatted(host, port, database);
    }

    /** 解析组件池大小：组件级覆盖 > MYSQL_POOL_SIZE > 组件既有默认。 */
    public static int resolvePoolSize(Settings settings, String component) {
        Settings.MysqlPoolSettings pool = settings == null ? null : settings.mysqlPool;
        if (pool != null) {
            int override = switch (component) {
                case "core" -> pool.coreSize;
                case "toollog" -> pool.toollogSize;
                case "memory" -> pool.memorySize;
                case "filestore" -> pool.filestoreSize;
                default -> 0;
            };
            if (override > 0) {
                return override;
            }
            if (pool.size > 0) {
                return pool.size;
            }
        }
        if ("memory".equals(component) && settings != null && settings.memory.mysqlPoolSize > 0) {
            return settings.memory.mysqlPoolSize;
        }
        return DEFAULT_POOL_SIZES.getOrDefault(component, 2);
    }

    /** 共享池上限：MYSQL_POOL_SIZE 非 0 时用它，否则为各组件解析值之和。 */
    public static int resolveSharedPoolSize(Settings settings) {
        if (settings != null && settings.mysqlPool.size > 0) {
            return settings.mysqlPool.size;
        }
        int sum = 0;
        for (String component : DEFAULT_POOL_SIZES.keySet()) {
            sum += resolvePoolSize(settings, component);
        }
        return Math.max(1, sum);
    }

    /** 取（或建）共享池；连接由调用方用完即还（try-with-resources 语义）。 */
    public static javax.sql.DataSource pool(String url, String user, String password) {
        return POOLS.computeIfAbsent(poolKey(url, user, password), k -> {
            Settings settings = configuredSettings;
            Settings.MysqlPoolSettings pool = settings == null ? null : settings.mysqlPool;
            int maxSize = settings == null ? 8 : resolveSharedPoolSize(settings);
            int minIdle = pool == null ? 1 : Math.min(pool.minSize, maxSize);
            long acquireTimeoutMillis = pool == null ? 10_000L
                    : Math.round(pool.acquireTimeoutSeconds * 1000.0);
            long connectTimeoutMillis = pool == null ? 10_000L
                    : Math.round(pool.connectTimeoutSeconds * 1000.0);
            // 无参构造 + setter：池懒启动（构造期不打连接），配置错误在
            // 首次 getConnection 才暴露——与原 DriverManager 语义等价。
            HikariDataSource ds = new HikariDataSource();
            ds.setJdbcUrl(url);
            ds.setUsername(user);
            ds.setPassword(password);
            ds.setMaximumPoolSize(Math.max(1, maxSize));
            ds.setMinimumIdle(Math.max(0, minIdle));
            ds.setConnectionTimeout(Math.max(250L, acquireTimeoutMillis));
            ds.setPoolName("agent-base-mysql-" + POOLS.size());
            ds.addDataSourceProperty("connectTimeout", String.valueOf(Math.max(1L, connectTimeoutMillis)));
            ds.addDataSourceProperty("socketTimeout", String.valueOf(SOCKET_TIMEOUT_MS));
            return ds;
        });
    }

    /** 当前配置对应的共享池是否已建立（/health 无池时回退 checkpointer 状态）。 */
    public static boolean hasPool(Settings settings) {
        if (settings == null) {
            return false;
        }
        Settings.CheckpointerSettings cp = settings.checkpointer;
        String url = jdbcUrl(cp.mysqlHost, cp.mysqlPort, cp.mysqlDatabase);
        return POOLS.containsKey(poolKey(url, cp.mysqlUser, cp.mysqlPassword.value()));
    }

    /** /health 探活：mysql 后端时尝试取连接执行 SELECT 1；失败返回 error。 */
    public static String probe(Settings settings) {
        try {
            Settings.CheckpointerSettings cp = settings.checkpointer;
            String url = jdbcUrl(cp.mysqlHost, cp.mysqlPort, cp.mysqlDatabase);
            try (java.sql.Connection conn = pool(url, cp.mysqlUser, cp.mysqlPassword.value()).getConnection();
                 java.sql.Statement st = conn.createStatement()) {
                st.execute("SELECT 1");
            }
            return "ok";
        } catch (Exception e) {
            return "error";
        }
    }

    /** 判断异常链中是否含瞬时 MySQL 错误（WP2 条目 22）。 */
    public static boolean isRetryableMysqlError(Throwable error, boolean write) {
        Set<Integer> codes = write ? WRITE_RETRYABLE_MYSQL_ERRNOS : RETRYABLE_MYSQL_ERRNOS;
        Throwable current = error;
        int guard = 0;
        while (current != null && guard++ < 16) {
            if (current instanceof SQLException sql && codes.contains(sql.getErrorCode())) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /**
     * 有限重试瞬时 MySQL 错误（指数退避，3 次尝试）；非瞬时错误立即抛出。
     * 写路径只重试死锁/锁等待；连接断开类错误只对读路径重试（写可能已在
     * 服务端提交，避免重复写）。
     */
    public static <T> T runWithRetry(boolean write, Supplier<T> operation) {
        RuntimeException last = null;
        for (int attempt = 0; attempt < RETRY_ATTEMPTS; attempt++) {
            try {
                return operation.get();
            } catch (RuntimeException e) {
                if (!isRetryableMysqlError(e, write) || attempt >= RETRY_ATTEMPTS - 1) {
                    throw e;
                }
                last = e;
                try {
                    Thread.sleep(RETRY_BASE_DELAY_MILLIS * (1L << attempt));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
        throw last == null ? new IllegalStateException("mysql retry exhausted") : last;
    }

    /** 当前已建池的指标快照（测试/运维观测用）。 */
    public static Map<String, Map<String, Long>> metricsSnapshot() {
        Map<String, Map<String, Long>> out = new LinkedHashMap<>();
        POOLS.forEach((key, ds) -> {
            HikariPoolMXBean mx = ds.getHikariPoolMXBean();
            Map<String, Long> values = new LinkedHashMap<>();
            values.put("active", mx == null ? 0L : (long) mx.getActiveConnections());
            values.put("idle", mx == null ? 0L : (long) mx.getIdleConnections());
            values.put("total", mx == null ? 0L : (long) mx.getTotalConnections());
            values.put("waiting", mx == null ? 0L : (long) mx.getThreadsAwaitingConnection());
            values.put("max", (long) ds.getMaximumPoolSize());
            out.put(ds.getPoolName(), values);
        });
        return out;
    }

    /** 渲染 Prometheus 文本（无池返回空串；label 为池名封闭集）。 */
    public static String renderMetrics() {
        Map<String, Map<String, Long>> snapshot = metricsSnapshot();
        if (snapshot.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Map<String, Long>> e : snapshot.entrySet()) {
            String pool = e.getKey();
            for (String metric : new String[]{"active", "idle", "total", "waiting", "max"}) {
                sb.append("mysql_pool_").append(metric)
                        .append("{pool=\"").append(pool).append("\"} ")
                        .append(e.getValue().get(metric)).append('\n');
            }
        }
        return sb.toString();
    }
}
