package io.github.paopaonb666.agentbase.core.storage;

/** SQL 方言抽象（W13）：MySQL 默认实现 + Postgres 参考实现。 */
public interface SqlDialect {

    String name();

    /** 分页子句（offset 0 时可省略 offset）。 */
    String limitOffset(int limit, int offset);

    /** upsert 语句（MySQL: ON DUPLICATE KEY UPDATE；Postgres: ON CONFLICT）。 */
    String upsert(String table, String[] keyColumns, String[] columns);

    /** 当前时间表达式（MySQL: NOW(6)；Postgres: CURRENT_TIMESTAMP）。 */
    String nowExpression();

    /** 自增主键列定义。 */
    String autoIncrementPrimaryKey(String column);

    /** 将 MySQL 风格 DDL 翻译为该方言可执行 DDL（参考实现用于 Postgres）。 */
    default String translateDdl(String mysqlDdl) {
        return mysqlDdl;
    }
}
