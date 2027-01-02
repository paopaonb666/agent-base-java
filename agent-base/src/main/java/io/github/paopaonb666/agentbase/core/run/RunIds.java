package io.github.paopaonb666.agentbase.core.run;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.UUID;

/** Run id 生成：UUIDv7 小写带连字符（RFC 9562；48 位毫秒时间 + 随机位）。 */
public final class RunIds {

    private static final SecureRandom RANDOM = new SecureRandom();

    private RunIds() {
    }

    public static String newRunId() {
        byte[] bytes = new byte[16];
        long millis = System.currentTimeMillis() & 0xFFFF_FFFF_FFFFL;
        bytes[0] = (byte) (millis >>> 40);
        bytes[1] = (byte) (millis >>> 32);
        bytes[2] = (byte) (millis >>> 24);
        bytes[3] = (byte) (millis >>> 16);
        bytes[4] = (byte) (millis >>> 8);
        bytes[5] = (byte) millis;
        byte[] random = new byte[10];
        RANDOM.nextBytes(random);
        bytes[6] = (byte) (0x70 | (random[0] & 0x0F));
        bytes[7] = random[1];
        bytes[8] = (byte) (0x80 | (random[2] & 0x3F));
        bytes[9] = random[3];
        bytes[10] = random[4];
        bytes[11] = random[5];
        bytes[12] = random[6];
        bytes[13] = random[7];
        bytes[14] = random[8];
        bytes[15] = random[9];
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        return new UUID(buffer.getLong(), buffer.getLong()).toString();
    }

    /**
     * fork 线程命名：取 run id 的随机尾段（UUIDv7 前 8 位是毫秒时间高位，
     * 同一 ~65s 窗口内多个 fork 会撞名并被 occupying run 判 409）。短 id 原样保留。
     */
    public static String forkThreadId(String module, String runId) {
        String safe = runId == null ? "" : runId;
        String token = safe.length() <= 12 ? safe : safe.substring(safe.length() - 12);
        return module + ":fork-" + token;
    }
}
