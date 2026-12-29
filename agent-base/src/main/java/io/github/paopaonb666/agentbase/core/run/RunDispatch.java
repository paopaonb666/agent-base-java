package io.github.paopaonb666.agentbase.core.run;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * 唯一投递入口（W1，v3 §1/§5.1/§5.3）：所有需要 worker 再来领一次的路径
 * （创建、reaper 重排、stale-queued 补发、THREAD_BUSY、drain 让出）都在
 * 调用方事务内调用 {@code enqueue}：
 * <ol>
 *   <li>{@code UPDATE runs SET dispatch_seq = dispatch_seq + 1}；</li>
 *   <li>同事务读回新 {@code dispatch_seq}；</li>
 *   <li>以 {@code md5("run.execute:" + run_id + ":" + dispatch_seq)} 为确定性
 *       event_id，{@code INSERT IGNORE} 写 {@code outbox_events}
 *       （{@code available_at = NOW(6) + delay}）。</li>
 * </ol>
 * attempt 不参与键；同一生产者重试同代次时同键 INSERT IGNORE 幂等。
 */
public final class RunDispatch {

    public static final String EVENT_TYPE = "run.execute";
    private static final int MD5_HEX_LENGTH = 32;

    private RunDispatch() {
    }

    /** 确定性 event_id：md5("run.execute:" + runId + ":" + dispatchSeq) 的 32 位小写十六进制。 */
    public static String eventId(String runId, int dispatchSeq) {
        return md5Hex(EVENT_TYPE + ":" + runId + ":" + dispatchSeq);
    }

    /** outbox payload：{"run_id":"..."}（runId 为 UUID，无需转义）。 */
    public static String payload(String runId) {
        return "{\"run_id\":\"" + runId + "\"}";
    }

    /** 事务内入队（延迟 0 秒）。 */
    public static String enqueue(Connection txConn, String runId) {
        return enqueue(txConn, runId, 0L);
    }

    /**
     * 在调用方 JDBC 事务内入队（W1 冻结签名；不 commit、不关闭连接）。
     *
     * @param txConn       调用方事务连接
     * @param runId        run id（必须已存在于 runs）
     * @param delaySeconds outbox available_at 延迟（秒；&lt;=0 表示立即可用）
     * @return 确定性 event_id
     */
    public static String enqueue(Connection txConn, String runId, long delaySeconds) {
        long delay = Math.max(0L, delaySeconds);
        try {
            int updated;
            try (PreparedStatement ps = txConn.prepareStatement(
                    "UPDATE runs SET dispatch_seq = dispatch_seq + 1 WHERE run_id = ?")) {
                ps.setString(1, runId);
                updated = ps.executeUpdate();
            }
            if (updated != 1) {
                throw new RunNotFoundException(runId);
            }
            int dispatchSeq;
            try (PreparedStatement ps = txConn.prepareStatement(
                    "SELECT dispatch_seq FROM runs WHERE run_id = ?")) {
                ps.setString(1, runId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new RunNotFoundException(runId);
                    }
                    dispatchSeq = rs.getInt(1);
                }
            }
            String eventId = eventId(runId, dispatchSeq);
            try (PreparedStatement ps = txConn.prepareStatement(
                    "INSERT IGNORE INTO outbox_events (event_id, event_type, payload_json,"
                            + " status, attempts, created_at, available_at)"
                            + " VALUES (?, ?, ?, 'pending', 0, NOW(6),"
                            + " DATE_ADD(NOW(6), INTERVAL ? SECOND))")) {
                ps.setString(1, eventId);
                ps.setString(2, EVENT_TYPE);
                ps.setString(3, payload(runId));
                ps.setLong(4, delay);
                ps.executeUpdate();
            }
            return eventId;
        } catch (SQLException e) {
            throw new IllegalStateException("run dispatch enqueue 失败: run=" + runId, e);
        }
    }

    /** 事务内入队（RunTx 抽象，RunService 使用；延迟 0）。 */
    public static String enqueue(RunTx tx, String runId) {
        return enqueue(tx, runId, 0L);
    }

    /** 事务内入队（RunTx 抽象；由存储实现落 dispatch_seq + outbox）。 */
    public static String enqueue(RunTx tx, String runId, long delaySeconds) {
        return tx.enqueueDispatch(runId, Math.max(0L, delaySeconds));
    }

    static String md5Hex(String value) {
        try {
            MessageDigest md5 = MessageDigest.getInstance("MD5");
            byte[] digest = md5.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(MD5_HEX_LENGTH);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 MD5 实现", e);
        }
    }
}
