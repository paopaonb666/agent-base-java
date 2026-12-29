package io.github.paopaonb666.agentbase.core.storage;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** WP2 条目 22：MySQL 瞬时错误分类与有限重试。 */
class MySqlPoolsRetryTest {

    private static SQLException sql(int code) {
        return new SQLException("err-" + code, "HY000", code);
    }

    @Test
    void classifiesTransientErrorsByReadWritePath() {
        for (int code : new int[]{1213, 1205, 2006, 2013}) {
            assertTrue(MySqlPools.isRetryableMysqlError(sql(code), false), "read " + code);
        }
        assertTrue(MySqlPools.isRetryableMysqlError(sql(1213), true));
        assertTrue(MySqlPools.isRetryableMysqlError(sql(1205), true));
        assertFalse(MySqlPools.isRetryableMysqlError(sql(2006), true), "写路径不重试连接断开");
        assertFalse(MySqlPools.isRetryableMysqlError(sql(2013), true));
        assertFalse(MySqlPools.isRetryableMysqlError(sql(1062), false), "非瞬时错误不重试");
        assertFalse(MySqlPools.isRetryableMysqlError(new RuntimeException("plain"), false));
        assertTrue(MySqlPools.isRetryableMysqlError(
                new RuntimeException("wrapped", sql(1213)), false), "沿 cause 链识别");
    }

    @Test
    void retriesTransientReadAndSucceeds() {
        AtomicInteger attempts = new AtomicInteger();
        String value = MySqlPools.runWithRetry(false, () -> {
            if (attempts.incrementAndGet() < 3) {
                throw new RuntimeException("transient", sql(2006));
            }
            return "ok";
        });
        assertEquals("ok", value);
        assertEquals(3, attempts.get());
    }

    @Test
    void givesUpAfterThreeAttemptsAndRethrows() {
        AtomicInteger attempts = new AtomicInteger();
        RuntimeException error = assertThrows(RuntimeException.class,
                () -> MySqlPools.runWithRetry(true, () -> {
                    attempts.incrementAndGet();
                    throw new RuntimeException("deadlock", sql(1213));
                }));
        assertEquals(3, attempts.get());
        assertTrue(error.getMessage().contains("deadlock"));
    }

    @Test
    void doesNotRetryNonTransientOrWriteConnectionDrop() {
        AtomicInteger attempts = new AtomicInteger();
        assertThrows(RuntimeException.class, () -> MySqlPools.runWithRetry(false, () -> {
            attempts.incrementAndGet();
            throw new RuntimeException("dup", sql(1062));
        }));
        assertEquals(1, attempts.get());

        attempts.set(0);
        assertThrows(RuntimeException.class, () -> MySqlPools.runWithRetry(true, () -> {
            attempts.incrementAndGet();
            throw new RuntimeException("conn lost", sql(2013));
        }));
        assertEquals(1, attempts.get());
    }
}
