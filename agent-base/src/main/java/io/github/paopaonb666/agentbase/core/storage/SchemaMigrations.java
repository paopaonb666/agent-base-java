package io.github.paopaonb666.agentbase.core.storage;

import org.slf4j.Logger;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 轻量 schema 迁移机制（#275）：{@code <component>_schema_versions} 表 +
 * 声明式迁移列表（每条 = 幂等 SQL 语句集 / 条件 DDL 步骤），构造期按序执行、
 * 已应用的跳过。对应 Python 侧 alembic 双链的 Java 对应物——列新增/索引变更/
 * 数据回填三类演进不再靠「构造期 PRAGMA 补列」散点硬编码。
 *
 * <p>失败语义：<b>fail-fast</b>——迁移执行失败抛
 * {@link IllegalStateException}（含迁移 id 与修复指向），拒绝带着缺失
 * 列/索引静默启动。
 *
 * <p>并发协议（0.6.0 主干改造 W1）：MySQL 执行通道在迁移前用
 * {@code GET_LOCK('agent_base_schema_migration', 30)} 领跑，迁移完
 * {@code RELEASE_LOCK}；拿不到锁按「另一实例正在迁移」重试等待，随后重读
 * 版本表。MySQL 8 不支持 {@code ADD COLUMN IF NOT EXISTS} /
 * {@code CREATE INDEX IF NOT EXISTS}，因此列/索引变更表达为
 * {@link EnsureColumn}/{@link EnsureIndex} 结构化步骤：先查
 * {@code information_schema} 再决定是否执行；建表语句本身保留
 * {@code CREATE TABLE IF NOT EXISTS}。
 */
public final class SchemaMigrations {

    /** 全局迁移锁名（跨组件共用同一把，避免 core/其它组件并行改库）。 */
    public static final String MIGRATION_LOCK = "agent_base_schema_migration";

    /** 一条迁移的结构化步骤；SQL 步骤按序执行，条件 DDL 先查元数据。 */
    public sealed interface Step permits SqlStep, EnsureColumn, EnsureIndex {
    }

    /** 直接执行的 SQL 语句（建表语句自带 IF NOT EXISTS）。 */
    public record SqlStep(String sql) implements Step {
    }

    /** 条件加列：仅当 information_schema 无该列时执行 {@code ddl}。 */
    public record EnsureColumn(String table, String column, String ddl) implements Step {
    }

    /** 条件加索引：仅当 information_schema 无该索引时执行 {@code ddl}。 */
    public record EnsureIndex(String table, String index, String ddl) implements Step {
    }

    /**
     * 一条声明式迁移：稳定 id（应用后不再重跑）+ 幂等语句集 / 条件步骤集。
     * 保留 {@code statements} 构造以兼容既有 0011/0012 迁移与测试；新迁移
     * 使用 {@link #ofSteps(String, String, Step...)}。
     */
    public record Migration(String id, String description, List<String> statements,
                            List<Step> steps) {
        public Migration(String id, String description, List<String> statements) {
            this(id, description, statements, List.of());
        }

        public Migration {
            statements = List.copyOf(statements);
            steps = List.copyOf(steps);
        }

        public static Migration ofSteps(String id, String description, Step... steps) {
            return new Migration(id, description, List.of(), List.of(steps));
        }

        public static Migration ofSteps(String id, String description, List<Step> steps) {
            return new Migration(id, description, List.of(), steps);
        }

        /** 迁移内容校验和：已应用迁移的定义漂移检测。 */
        public String checksum() {
            StringBuilder sb = new StringBuilder();
            sb.append(id).append('|').append(description).append('|');
            for (String sql : statements) sb.append(sql).append(';');
            for (Step step : steps) {
                switch (step) {
                    case SqlStep s -> sb.append("sql:").append(s.sql()).append(';');
                    case EnsureColumn c -> sb.append("col:").append(c.table()).append('.')
                            .append(c.column()).append('=').append(c.ddl()).append(';');
                    case EnsureIndex i -> sb.append("idx:").append(i.table()).append('.')
                            .append(i.index()).append('=').append(i.ddl()).append(';');
                }
            }
            try {
                java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                return java.util.HexFormat.of().formatHex(md.digest(
                        sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** 目标库的执行通道（方言差异由调用方适配）。 */
    public interface Executor {

        /** 幂等创建版本表。 */
        void ensureVersionsTable(String table) throws Exception;

        /** 记录一条已应用的迁移 id（与业务语句同一事务语义由方言自决）。 */
        void recordVersion(String table, String id) throws Exception;

        /** 记录迁移 id + 内容校验和；默认忽略校验和（旧通道兼容）。 */
        default void recordVersion(String table, String id, String checksum) throws Exception {
            recordVersion(table, id);
        }

        /** 已应用的迁移 id 集合（表为空时返回空集）。 */
        List<String> appliedVersions(String table) throws Exception;

        /** 已应用迁移的校验和（id -> checksum）；不支持的通道返回空表。 */
        default java.util.Map<String, String> appliedChecksums(String table) throws Exception {
            return java.util.Map.of();
        }

        /** 执行一条迁移语句。 */
        void execute(String sql) throws Exception;

        /**
         * 获取迁移互斥锁；返回 true 表示本次持有（须在 finally 释放）。
         * 默认无锁（内存/测试通道）；MySQL 通道覆盖为 {@code GET_LOCK}。
         */
        default boolean tryAcquireLock(String lockName, int timeoutSeconds) throws Exception {
            return true;
        }

        /** 释放迁移互斥锁；未持有时应为安全空操作。 */
        default void releaseLock(String lockName) throws Exception {
        }

        /** 表是否存在某列（条件 DDL 用）；不支持的通道默认抛错。 */
        default boolean columnExists(String table, String column) throws Exception {
            throw new UnsupportedOperationException(
                    "conditional DDL requires a metadata-aware executor: " + table + "." + column);
        }

        /** 表是否存在某索引（条件 DDL 用）；不支持的通道默认抛错。 */
        default boolean indexExists(String table, String index) throws Exception {
            throw new UnsupportedOperationException(
                    "conditional DDL requires a metadata-aware executor: " + table + "." + index);
        }
    }

    private static final int LOCK_ATTEMPTS = 3;
    private static final int LOCK_TIMEOUT_SECONDS = 30;

    private SchemaMigrations() {
    }

    /**
     * 按序应用未执行的迁移；版本表名 = {@code <component>_schema_versions}。
     * 全部步骤成功后记版本——执行失败即抛（fail-fast，见类注释）。
     */
    public static void apply(String component, Executor executor,
                             List<Migration> migrations, Logger log) {
        String table = component + "_schema_versions";
        boolean locked = false;
        try {
            for (int attempt = 0; attempt < LOCK_ATTEMPTS && !locked; attempt++) {
                locked = executor.tryAcquireLock(MIGRATION_LOCK, LOCK_TIMEOUT_SECONDS);
                if (!locked) {
                    log.warn("schema migration: 等待迁移锁超时（第 {} 次，component={}）",
                            attempt + 1, component);
                }
            }
            if (!locked) {
                throw new IllegalStateException(
                        "schema migration 无法获取迁移锁 '" + MIGRATION_LOCK + "'（component="
                                + component + "）；请检查是否有其它实例长时间占用迁移");
            }
            executor.ensureVersionsTable(table);
            Set<String> applied = new HashSet<>(executor.appliedVersions(table));
            java.util.Map<String, String> checksums = executor.appliedChecksums(table);
            for (Migration migration : migrations) {
                if (applied.contains(migration.id())) {
                    String recorded = checksums.get(migration.id());
                    if (recorded != null && !recorded.isBlank()
                            && !recorded.equals(migration.checksum())) {
                        throw new IllegalStateException("schema migration checksum mismatch: "
                                + migration.id() + "（定义已变更，已应用库记录=" + recorded
                                + "，当前=" + migration.checksum() + "）");
                    }
                    continue;
                }
                try {
                    for (String sql : migration.statements()) {
                        executor.execute(sql);
                    }
                    for (Step step : migration.steps()) {
                        applyStep(executor, step);
                    }
                    executor.recordVersion(table, migration.id(), migration.checksum());
                    log.info("schema migration applied: {} ({})", migration.id(),
                            migration.description());
                } catch (Exception migrationError) {
                    // fail-fast：带迁移 id 与修复指向，拒绝带缺失列/索引静默启动
                    throw new IllegalStateException(
                            "schema migration '" + migration.id() + "'（" + migration.description()
                                    + "）失败：" + migrationError.getMessage()
                                    + "；请检查 " + table + " 表与库状态后重试", migrationError);
                }
            }
        } catch (Exception e) {
            if (e instanceof IllegalStateException stateError) {
                throw stateError;
            }
            throw new IllegalStateException(
                    "schema migration 失败（component=" + component + "）：" + e.getMessage()
                            + "；请检查 " + table + " 表与库状态后重试", e);
        } finally {
            if (locked) {
                try {
                    executor.releaseLock(MIGRATION_LOCK);
                } catch (Exception releaseError) {
                    log.warn("schema migration: 释放迁移锁失败（锁随连接关闭自动释放）: {}",
                            releaseError.getMessage());
                }
            }
        }
    }

    /** 只读预检：返回尚未应用的迁移 id（不执行任何 DDL）。 */
    public static List<String> pendingIds(Executor executor, List<Migration> migrations) {
        try {
            String table = "core_schema_versions";
            Set<String> applied = new HashSet<>(executor.appliedVersions(table));
            List<String> pending = new java.util.ArrayList<>();
            for (Migration migration : migrations) {
                if (!applied.contains(migration.id())) {
                    pending.add(migration.id());
                }
            }
            return pending;
        } catch (Exception e) {
            throw new IllegalStateException("schema migration 预检失败：" + e.getMessage(), e);
        }
    }

    private static void applyStep(Executor executor, Step step) throws Exception {
        switch (step) {
            case SqlStep sql -> executor.execute(sql.sql());
            case EnsureColumn column -> {
                if (!executor.columnExists(column.table(), column.column())) {
                    executor.execute(column.ddl());
                }
            }
            case EnsureIndex index -> {
                if (!executor.indexExists(index.table(), index.index())) {
                    executor.execute(index.ddl());
                }
            }
        }
    }
}
