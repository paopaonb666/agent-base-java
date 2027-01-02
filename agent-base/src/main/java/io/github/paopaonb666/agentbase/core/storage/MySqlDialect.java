package io.github.paopaonb666.agentbase.core.storage;

import java.util.StringJoiner;

/** MySQL 方言（默认生产方言）。 */
public final class MySqlDialect implements SqlDialect {

    public static final MySqlDialect INSTANCE = new MySqlDialect();

    @Override public String name() { return "mysql"; }

    @Override
    public String limitOffset(int limit, int offset) {
        return " LIMIT " + Math.max(1, limit) + (offset > 0 ? " OFFSET " + offset : "");
    }

    @Override
    public String upsert(String table, String[] keyColumns, String[] columns) {
        StringJoiner cols = new StringJoiner(", ");
        StringJoiner marks = new StringJoiner(", ");
        for (String c : columns) {
            cols.add("`" + c + "`");
            marks.add("?");
        }
        StringJoiner updates = new StringJoiner(", ");
        for (String c : columns) {
            boolean key = false;
            for (String k : keyColumns) {
                if (k.equals(c)) { key = true; break; }
            }
            if (!key) {
                updates.add("`" + c + "` = VALUES(`" + c + "`)");
            }
        }
        return "INSERT INTO `" + table + "` (" + cols + ") VALUES (" + marks
                + ") ON DUPLICATE KEY UPDATE " + updates;
    }

    @Override public String nowExpression() { return "NOW(6)"; }

    @Override public String autoIncrementPrimaryKey(String column) {
        return "`" + column + "` BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY";
    }
}
