package io.github.paopaonb666.agentbase.core.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * MySQL 基座 schema 自举（W1）：先执行 {@link CoreStoreDdl#MYSQL_DDLS}
 * 的 {@code CREATE TABLE IF NOT EXISTS}，再按序应用
 * {@link CoreStoreDdl#MYSQL_MIGRATIONS}（0011–0014，含 0013/0014 Run 存储
 * 内核与 {@code GET_LOCK} 并发迁移）。{@link MysqlCoreStore} 与
 * {@link io.github.paopaonb666.agentbase.core.run.MysqlRunStore} 共用此入口。
 */
public final class MysqlSchema {

    private static final Logger LOG = LoggerFactory.getLogger(MysqlSchema.class);

    private MysqlSchema() {
    }

    /** 在给定连接上幂等自举基座表与迁移（连接由调用方持有）。 */
    public static void ensure(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            for (String ddl : CoreStoreDdl.MYSQL_DDLS) {
                st.execute(ddl);
            }
        }
        SchemaMigrations.apply("core", new MysqlMigrationExecutor(conn),
                CoreStoreDdl.MYSQL_MIGRATIONS, LOG);
    }
}
