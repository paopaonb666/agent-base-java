package io.github.paopaonb666.agentbase.core.storage;

import java.util.StringJoiner;

/** Postgres 方言参考实现（SQL 差异集中在此，便于后续接入 PG 存储）。 */
public final class PostgresDialect implements SqlDialect {

    public static final PostgresDialect INSTANCE = new PostgresDialect();

    @Override public String name() { return "postgres"; }

    @Override
    public String limitOffset(int limit, int offset) {
        return " LIMIT " + Math.max(1, limit) + (offset > 0 ? " OFFSET " + offset : "");
    }

    @Override
    public String upsert(String table, String[] keyColumns, String[] columns) {
        StringJoiner cols = new StringJoiner(", ");
        StringJoiner marks = new StringJoiner(", ");
        for (String c : columns) {
            cols.add(c);
            marks.add("?");
        }
        StringJoiner updates = new StringJoiner(", ");
        for (String c : columns) {
            boolean key = false;
            for (String k : keyColumns) {
                if (k.equals(c)) { key = true; break; }
            }
            if (!key) {
                updates.add(c + " = EXCLUDED." + c);
            }
        }
        return "INSERT INTO " + table + " (" + cols + ") VALUES (" + marks
                + ") ON CONFLICT (" + String.join(", ", keyColumns) + ") DO UPDATE SET " + updates;
    }

    @Override public String nowExpression() { return "CURRENT_TIMESTAMP"; }

    @Override public String autoIncrementPrimaryKey(String column) {
        return column + " BIGSERIAL PRIMARY KEY";
    }

    @Override
    public String translateDdl(String mysqlDdl) {
        if (mysqlDdl == null) {
            return null;
        }
        String sql = mysqlDdl.replace("`", "");
        sql = sql.replaceAll("(?i)LONGTEXT", "TEXT");
        sql = sql.replaceAll("(?i)ENGINE=InnoDB\\s+DEFAULT\\s+CHARSET=utf8mb4", "");
        sql = sql.replaceAll("(?i)ENGINE=InnoDB", "");
        sql = sql.replaceAll("(?i)\\bBIGINT\\s+NOT\\s+NULL\\s+AUTO_INCREMENT(\\s+PRIMARY\\s+KEY)?", "BIGSERIAL$1");
        sql = sql.replaceAll("(?i)KEY\\s+[a-zA-Z0-9_]+\\s*\\([^)]*\\)\\s*,?", "");
        sql = sql.replaceAll(",\\s*\\)", "\\n)");
        sql = sql.replaceAll("(?i)WITH\\s+PARSER\\s+ngram", "");
        return sql;
    }
}
