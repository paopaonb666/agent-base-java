package io.github.paopaonb666.agentbase.memory.store;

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
 * 测试专用 SQL 记忆后端：H2 MySQL 兼容模式 + {@link MemoryDdl#MYSQL_DDLS}。
 *
 * <p>ADR-016 移除 SQLite 后端与 sqlite-jdbc 后，用 H2 的 MySQL 模式继续
 * 覆盖 {@link AbstractSqlMemoryStore} 的 SQL 与行编解码；时间戳转换与
 * {@link MysqlMemoryStore} 同口径（LocalDateTime / Timestamp / 字符串）。
 * 生产运行时不会装配本类。
 */
public final class H2MemoryStore extends AbstractSqlMemoryStore {

    private static final Logger LOG = LoggerFactory.getLogger(H2MemoryStore.class);

    private final Connection conn;

    public H2MemoryStore() {
        String name = "mem_" + System.nanoTime();
        try {
            this.conn = DriverManager.getConnection(
                    "jdbc:h2:mem:" + name + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
            try (Statement st = conn.createStatement()) {
                for (String ddl : MemoryDdl.MYSQL_DDLS) {
                    st.execute(ddl);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("h2 memory store: 初始化失败", e);
        }
    }

    @Override
    protected int execute(String sql, Object... params) {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bind(ps, params);
            return Math.max(ps.executeUpdate(), 0);
        } catch (SQLException e) {
            throw new IllegalStateException("h2 memory store: 语句执行失败", e);
        }
    }

    @Override
    protected List<Object[]> fetchAll(String sql, Object... params) {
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
        } catch (SQLException e) {
            throw new IllegalStateException("h2 memory store: 查询失败", e);
        }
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
            return toEpochSeconds(timestamp.toLocalDateTime());
        }
        try {
            return toEpochSeconds(LocalDateTime.parse(String.valueOf(value), FLEX_TS));
        } catch (DateTimeParseException e) {
            LOG.warn("h2 memory store: 无法解析时间戳 {}，按当前时间兜底", value);
            return epochNow();
        }
    }

    @Override
    public void close() {
        try {
            conn.close();
        } catch (SQLException e) {
            LOG.debug("h2 memory store: close failed", e);
        }
    }
}
