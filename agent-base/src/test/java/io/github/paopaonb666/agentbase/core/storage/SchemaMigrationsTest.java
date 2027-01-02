package io.github.paopaonb666.agentbase.core.storage;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 轻量 schema 迁移机制（#275）：按序应用、已应用跳过、版本记录、
 * 失败 fail-fast 且不记版本（重入安全依赖语句幂等）。
 */
class SchemaMigrationsTest {

    /** 记录全部动作的内存执行通道。 */
    private static final class FakeExecutor implements SchemaMigrations.Executor {
        final List<String> appliedSql = new ArrayList<>();
        final Set<String> versions = new LinkedHashSet<>();
        final Map<String, String> checksums = new LinkedHashMap<>();
        final Set<String> columns = new LinkedHashSet<>();
        final Set<String> indexes = new LinkedHashSet<>();
        int lockAttempts = 0;
        int releaseCount = 0;
        int failuresBeforeLock = 0;
        private String failOnSql = null;

        void failNextTimeOn(String sqlFragment) {
            failOnSql = sqlFragment;
        }

        @Override
        public boolean tryAcquireLock(String lockName, int timeoutSeconds) {
            lockAttempts++;
            if (failuresBeforeLock > 0) {
                failuresBeforeLock--;
                return false;
            }
            return true;
        }

        @Override
        public void releaseLock(String lockName) {
            releaseCount++;
        }

        @Override
        public boolean columnExists(String table, String column) {
            return columns.contains(table + "." + column);
        }

        @Override
        public boolean indexExists(String table, String index) {
            return indexes.contains(table + "." + index);
        }

        @Override
        public void ensureVersionsTable(String table) {
            appliedSql.add("ensure:" + table);
        }

        @Override
        public void recordVersion(String table, String id) {
            versions.add(id);
        }

        @Override
        public void recordVersion(String table, String id, String checksum) {
            versions.add(id);
            checksums.put(id, checksum);
        }

        @Override
        public Map<String, String> appliedChecksums(String table) {
            return Map.copyOf(checksums);
        }

        @Override
        public List<String> appliedVersions(String table) {
            return List.copyOf(versions);
        }

        @Override
        public void execute(String sql) {
            if (failOnSql != null && sql.contains(failOnSql)) {
                throw new RuntimeException("boom: " + sql);
            }
            appliedSql.add(sql);
        }
    }

    private static final List<SchemaMigrations.Migration> MIGRATIONS = List.of(
            new SchemaMigrations.Migration("001_a", "第一版",
                    List.of("CREATE INDEX IF NOT EXISTS idx_a ON t (a)")),
            new SchemaMigrations.Migration("002_b", "第二版",
                    List.of("ALTER TABLE t ADD COLUMN b TEXT", "CREATE INDEX IF NOT EXISTS idx_b ON t (b)")));

    @Test
    void appliesPendingInOrderAndRecordsVersions() {
        FakeExecutor executor = new FakeExecutor();
        SchemaMigrations.apply("test", executor, MIGRATIONS,
                LoggerFactory.getLogger(SchemaMigrationsTest.class));
        assertEquals(List.of("ensure:test_schema_versions",
                "CREATE INDEX IF NOT EXISTS idx_a ON t (a)",
                "ALTER TABLE t ADD COLUMN b TEXT",
                "CREATE INDEX IF NOT EXISTS idx_b ON t (b)"), executor.appliedSql);
        assertEquals(Set.of("001_a", "002_b"), executor.versions);
    }

    @Test
    void alreadyAppliedMigrationsAreSkipped() {
        FakeExecutor executor = new FakeExecutor();
        executor.versions.add("001_a");
        SchemaMigrations.apply("test", executor, MIGRATIONS,
                LoggerFactory.getLogger(SchemaMigrationsTest.class));
        // 只剩 002 的两条语句（ensure 行除外）
        List<String> statements = statementsWithoutEnsure(executor);
        assertEquals(List.of("ALTER TABLE t ADD COLUMN b TEXT",
                "CREATE INDEX IF NOT EXISTS idx_b ON t (b)"), statements);
    }

    @Test
    void rerunIsANoOp() {
        FakeExecutor executor = new FakeExecutor();
        SchemaMigrations.apply("test", executor, MIGRATIONS,
                LoggerFactory.getLogger(SchemaMigrationsTest.class));
        SchemaMigrations.apply("test", executor, MIGRATIONS,
                LoggerFactory.getLogger(SchemaMigrationsTest.class));
        assertEquals(3, statementsWithoutEnsure(executor).size()); // 重跑不执行语句
    }

    private static List<String> statementsWithoutEnsure(FakeExecutor executor) {
        return executor.appliedSql.stream()
                .filter(sql -> !sql.startsWith("ensure:")).toList();
    }

    @Test
    void acquiresAndReleasesMigrationLock() {
        FakeExecutor executor = new FakeExecutor();
        SchemaMigrations.apply("test", executor, MIGRATIONS,
                LoggerFactory.getLogger(SchemaMigrationsTest.class));
        assertEquals(1, executor.lockAttempts);
        assertEquals(1, executor.releaseCount);
    }

    @Test
    void retriesLockBeforeApplyingAndReleasesAfterSuccess() {
        FakeExecutor executor = new FakeExecutor();
        executor.failuresBeforeLock = 2;
        SchemaMigrations.apply("test", executor, MIGRATIONS,
                LoggerFactory.getLogger(SchemaMigrationsTest.class));
        assertEquals(3, executor.lockAttempts);
        assertEquals(1, executor.releaseCount);
        assertEquals(Set.of("001_a", "002_b"), executor.versions);
    }

    @Test
    void lockExhaustionFailsFastWithoutApplyingOrRecording() {
        FakeExecutor executor = new FakeExecutor();
        executor.failuresBeforeLock = 3;
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> SchemaMigrations.apply("test", executor, MIGRATIONS,
                        LoggerFactory.getLogger(SchemaMigrationsTest.class)));
        assertTrue(error.getMessage().contains("agent_base_schema_migration"));
        assertEquals(3, executor.lockAttempts);
        assertEquals(0, executor.releaseCount);
        assertEquals(Set.of(), executor.versions);
        assertEquals(List.of(), executor.appliedSql);
    }

    @Test
    void conditionalStepsQueryMetadataAndOnlyApplyMissingDdl() {
        FakeExecutor executor = new FakeExecutor();
        executor.columns.add("t.existing_col");
        executor.indexes.add("t.idx_existing");
        SchemaMigrations.Migration migration = SchemaMigrations.Migration.ofSteps("003_c", "条件 DDL",
                new SchemaMigrations.SqlStep("CREATE TABLE IF NOT EXISTS t (id INT)"),
                new SchemaMigrations.EnsureColumn("t", "existing_col", "ALTER TABLE t ADD COLUMN existing_col INT"),
                new SchemaMigrations.EnsureColumn("t", "missing_col", "ALTER TABLE t ADD COLUMN missing_col INT"),
                new SchemaMigrations.EnsureIndex("t", "idx_existing", "ALTER TABLE t ADD KEY idx_existing (id)"),
                new SchemaMigrations.EnsureIndex("t", "idx_missing", "ALTER TABLE t ADD KEY idx_missing (id)"));
        SchemaMigrations.apply("test", executor, List.of(migration),
                LoggerFactory.getLogger(SchemaMigrationsTest.class));
        assertEquals(List.of("CREATE TABLE IF NOT EXISTS t (id INT)",
                "ALTER TABLE t ADD COLUMN missing_col INT",
                "ALTER TABLE t ADD KEY idx_missing (id)"), statementsWithoutEnsure(executor));
        assertEquals(Set.of("003_c"), executor.versions);
    }

    @Test
    void failingMigrationAbortsAndDoesNotRecordVersion() {
        FakeExecutor executor = new FakeExecutor();
        executor.failNextTimeOn("ADD COLUMN b");
        List<SchemaMigrations.Migration> two = List.of(
                MIGRATIONS.get(0), MIGRATIONS.get(1));
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> SchemaMigrations.apply("test", executor, two,
                        LoggerFactory.getLogger(SchemaMigrationsTest.class)));
        assertTrue(error.getMessage().contains("002_b"));
        assertTrue(error.getMessage().contains("test_schema_versions"));
        // 001 成功已记版本；002 失败未记——修复后重跑只补 002
        assertEquals(Set.of("001_a"), executor.versions);
    }

    @Test
    void checksumDriftFailsFastWithClearMessage() {
        FakeExecutor executor = new FakeExecutor();
        SchemaMigrations.apply("test", executor, MIGRATIONS,
                LoggerFactory.getLogger(SchemaMigrationsTest.class));
        String recorded = executor.checksums.get("001_a");
        List<SchemaMigrations.Migration> drifted = List.of(
                new SchemaMigrations.Migration("001_a", "第一版（已改动）",
                        List.of("CREATE INDEX IF NOT EXISTS idx_a_changed ON t (a)")),
                MIGRATIONS.get(1));
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> SchemaMigrations.apply("test", executor, drifted,
                        LoggerFactory.getLogger(SchemaMigrationsTest.class)));
        assertTrue(error.getMessage().contains("checksum mismatch"), error.getMessage());
        assertTrue(error.getMessage().contains("001_a"), error.getMessage());
        assertTrue(error.getMessage().contains(recorded), error.getMessage());
        // 漂移 fail-fast：后续迁移不再执行。
        assertEquals(Set.of("001_a", "002_b"), executor.versions);
        assertTrue(executor.appliedSql.stream().noneMatch(s -> s.contains("idx_a_changed")));
    }

    @Test
    void failedMigrationRecoversOnRetryWithoutReapplyingEarlierMigrations() {
        FakeExecutor executor = new FakeExecutor();
        executor.failNextTimeOn("ADD COLUMN b");
        assertThrows(IllegalStateException.class,
                () -> SchemaMigrations.apply("test", executor, MIGRATIONS,
                        LoggerFactory.getLogger(SchemaMigrationsTest.class)));
        assertEquals(Set.of("001_a"), executor.versions);
        executor.failNextTimeOn(null);
        SchemaMigrations.apply("test", executor, MIGRATIONS,
                LoggerFactory.getLogger(SchemaMigrationsTest.class));
        assertEquals(Set.of("001_a", "002_b"), executor.versions);
        assertEquals(1, executor.appliedSql.stream().filter(s -> s.contains("idx_a")).count());
        assertTrue(executor.appliedSql.stream().anyMatch(s -> s.contains("idx_b")));
    }

}
