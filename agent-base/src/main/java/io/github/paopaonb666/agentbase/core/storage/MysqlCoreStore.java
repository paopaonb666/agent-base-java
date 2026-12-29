package io.github.paopaonb666.agentbase.core.storage;

import io.github.paopaonb666.agentbase.core.config.Settings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

/**
 * MySQL 基座表后端：每操作一条 {@code DriverManager} 短连接。
 *
 * <p>连接模型（与 Python 侧的差异及依据）：Python 用 aiomysql 小连接池
 * （size=2——线程索引/计划快照是低频读写，每轮一到两次，与记忆池分开是
 * 为了让"关掉记忆"的部署不必为记忆流量付费）。Java 侧改为每操作开一条
 * 短连接、用完即关：低频语义下开销等价，且免去连接池的维护。
 *
 * <p>建表惰性执行一次（{@code CREATE TABLE IF NOT EXISTS} 幂等，并发重复
 * 执行无害）。构造期<b>不</b>建连——对应 Python 侧连接池与建表都在首个
 * 操作上惰性发生：装配期网络抖动只会让首个操作失败重试，而不会把线程
 * 索引/计划快照永久降级到重启。
 */
public final class MysqlCoreStore extends AbstractSqlCoreStore {

    private static final Logger LOG = LoggerFactory.getLogger(MysqlCoreStore.class);

    private final String url;
    private final String user;
    private final String password;
    /** 建表是否已就绪（只执行一次）。 */
    private volatile boolean tableReady = false;

    /** 复用 CheckpointerSettings 的 MySQL 参数（与对话状态同一服务器）。 */
    public MysqlCoreStore(Settings.CheckpointerSettings s) {
        // A-5：URL 规范串单源 MySqlPools.jdbcUrl（此前内联同参串，杜绝漂移）。
        this.url = MySqlPools.jdbcUrl(s.mysqlHost, s.mysqlPort, s.mysqlDatabase);
        this.user = s.mysqlUser;
        this.password = s.mysqlPassword.value();
        // 不在构造期建连：惰性建表挂在 execute/fetchAll 的 ensureTables 上
        // （Python 语义——首个操作自愈，装配永远成功）。
    }

    private Connection open() throws SQLException {
        // #161：短连接换共享 HikariCP 池（与 checkpointer/记忆 store/工具
        // 日志同批合并）。
        return MySqlPools.pool(url, user, password).getConnection();
    }

    private void ensureTables(Connection conn) throws SQLException {
        if (tableReady) {
            return;
        }
        try (Statement st = conn.createStatement()) {
            for (String ddl : CoreStoreDdl.MYSQL_DDLS) {
                st.execute(ddl);
            }
        }
        // 对齐 Python alembic 0011/0012：声明式迁移记录到 core_schema_versions，
        // 已应用的跳过；语句幂等，全新库与存量库都能安全执行。
        SchemaMigrations.apply("core", new MysqlMigrationExecutor(conn),
                CoreStoreDdl.MYSQL_MIGRATIONS, LOG);
        tableReady = true;
    }

    /** MySQL 方言的迁移执行通道（连接为本次操作私有）。 */
    private static final class MysqlMigrationExecutor implements SchemaMigrations.Executor {
        private final Connection conn;

        MysqlMigrationExecutor(Connection conn) {
            this.conn = conn;
        }

        @Override
        public void ensureVersionsTable(String table) throws SQLException {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE IF NOT EXISTS `" + table + "` ("
                        + "`id` VARCHAR(128) NOT NULL, "
                        + "`applied_at` TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, "
                        + "PRIMARY KEY (`id`)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            }
        }

        @Override
        public void recordVersion(String table, String id) throws SQLException {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT IGNORE INTO `" + table + "` (`id`) VALUES (?)")) {
                ps.setString(1, id);
                ps.executeUpdate();
            }
        }

        @Override
        public List<String> appliedVersions(String table) throws SQLException {
            List<String> ids = new ArrayList<>();
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT `id` FROM `" + table + "`")) {
                while (rs.next()) {
                    ids.add(rs.getString(1));
                }
            }
            return ids;
        }

        @Override
        public void execute(String sql) throws SQLException {
            try (Statement st = conn.createStatement()) {
                st.execute(sql);
            }
        }
    }

    @Override
    protected int execute(String sql, Object... params) {
        return MySqlPools.runWithRetry(true, () -> {
            try (Connection conn = open()) {
                ensureTables(conn);
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    bind(ps, params);
                    return ps.executeUpdate();
                }
            } catch (SQLException e) {
                throw new IllegalStateException("mysql core store: 语句执行失败", e);
            }
        });
    }

    @Override
    protected List<Object[]> fetchAll(String sql, Object... params) {
        return MySqlPools.runWithRetry(false, () -> {
            try (Connection conn = open()) {
                ensureTables(conn);
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    bind(ps, params);
                    try (ResultSet rs = ps.executeQuery()) {
                        int columns = rs.getMetaData().getColumnCount();
                        List<Object[]> rows = new ArrayList<>();
                        while (rs.next()) {
                            Object[] row = new Object[columns];
                            for (int i = 0; i < columns; i++) {
                                row[i] = rs.getObject(i + 1);
                            }
                            rows.add(row);
                        }
                        return rows;
                    }
                }
            } catch (SQLException e) {
                throw new IllegalStateException("mysql core store: 查询失败", e);
            }
        });
    }

    @Override
    protected Object toSqlTs(double epochSeconds) {
        return toLocalDateTime(epochSeconds);
    }

    @Override
    protected double fromSqlTs(Object value) {
        if (value instanceof LocalDateTime dateTime) {
            return toEpochSeconds(dateTime);
        }
        if (value instanceof java.sql.Timestamp timestamp) {
            // 与记忆包 MySQL 后端同口径：经 LocalDateTime 走微秒转换，
            // 避免 Timestamp.getTime() 的毫秒截断（#301 同病）。
            return toEpochSeconds(timestamp.toLocalDateTime());
        }
        try {
            return toEpochSeconds(LocalDateTime.parse(String.valueOf(value), FLEX_TS));
        } catch (DateTimeParseException e) {
            LOG.warn("mysql core store: 无法解析时间戳 {}，按当前时间兜底", value);
            return epochNow();
        }
    }

    /** 无常驻资源可释放（每操作短连接用完即关；对应 Python aclose 关池）。 */
    @Override
    public void close() {
        LOG.debug("mysql core store: close（无常驻连接，空操作）");
    }
}
