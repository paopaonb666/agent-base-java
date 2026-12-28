package io.github.paopaonb666.agentbase.core;

/**
 * Redis 键命名规范（WP1 条目 38）：集中定义逻辑键与 TTL 口径。
 *
 * <p>所有键由 {@code RedisService} 统一拼接 {@code REDIS_KEY_PREFIX}；调用方
 * 只使用这里的函数，不散落硬编码前缀。键空间与 TTL 约定：
 *
 * <table>
 *   <tr><th>函数</th><th>逻辑键</th><th>用途</th><th>TTL</th></tr>
 *   <tr><td>{@link #nonce}</td><td>{@code nonce:{user_id}:{nonce}}</td><td>防重放 nonce</td><td>2×重放窗口</td></tr>
 *   <tr><td>{@link #runLock}</td><td>{@code lock:run:{thread_id}}</td><td>同线程运行互斥</td><td>60s（TTL/3 续租）</td></tr>
 *   <tr><td>{@link #treeLock}</td><td>{@code lock:tree:{thread_id}}</td><td>消息树写锁</td><td>60s（TTL/3 续租）</td></tr>
 *   <tr><td>{@link #snapshot}</td><td>{@code snap:{thread_id}/{user_id}/{agent_id}}</td><td>冻结注入段缓存</td><td>快照 TTL</td></tr>
 *   <tr><td>{@link #sseChannel}</td><td>{@code sse:{thread_id}}</td><td>SSE 事件镜像频道</td><td>无（Pub/Sub）</td></tr>
 *   <tr><td>{@link #embedding}</td><td>{@code emb:{model}:{sha256}}</td><td>查询 embedding 缓存</td><td>3600s</td></tr>
 *   <tr><td>{@link #rateLimit}</td><td>{@code rl:{scope}:{key}}</td><td>令牌桶计数</td><td>窗口长度</td></tr>
 *   <tr><td>{@link #idempotency}</td><td>{@code idem:{key}}</td><td>幂等键占位 / 结果指针</td><td>幂等 TTL</td></tr>
 * </table>
 */
public final class RedisKeys {

    public static final String NONCE_PREFIX = "nonce:";
    public static final String RUN_LOCK_PREFIX = "lock:run:";
    public static final String TREE_LOCK_PREFIX = "lock:tree:";
    public static final String SNAPSHOT_PREFIX = "snap:";
    public static final String SSE_PREFIX = "sse:";
    public static final String EMBEDDING_PREFIX = "emb:";
    public static final String EMBEDDING_LOCK_PREFIX = "lock:emb:";
    public static final String RATE_LIMIT_PREFIX = "rl:";
    public static final String IDEMPOTENCY_PREFIX = "idem:";

    private RedisKeys() {}

    /** 防重放 nonce 键（与 auth 历史格式一致）。 */
    public static String nonce(String userId, String nonce) {
        return NONCE_PREFIX + userId + ":" + nonce;
    }

    /** 同线程运行互斥锁键（WP1 条目 27）。 */
    public static String runLock(String threadId) {
        return RUN_LOCK_PREFIX + threadId;
    }

    /** 消息树写锁键（与 core/storage/tree 历史格式一致）。 */
    public static String treeLock(String threadId) {
        return TREE_LOCK_PREFIX + threadId;
    }

    /** 冻结注入段缓存键（线程在前，purgeThread 按前缀清理）。 */
    public static String snapshot(String userId, String agentId, String threadId, String summaryNode) {
        String base = SNAPSHOT_PREFIX + threadId + "/" + userId + "/" + agentId;
        return summaryNode == null || summaryNode.isEmpty() ? base : base + "/" + summaryNode;
    }

    /** 冻结注入段缓存键（无 summary 节点）。 */
    public static String snapshot(String userId, String agentId, String threadId) {
        return snapshot(userId, agentId, threadId, "");
    }

    /** SSE 事件镜像频道名。 */
    public static String sseChannel(String threadId) {
        return SSE_PREFIX + threadId;
    }

    /** 查询 embedding 缓存键（digest 为文本的 sha256 十六进制）。 */
    public static String embedding(String model, String digest) {
        return EMBEDDING_PREFIX + model + ":" + digest;
    }

    /** 限流令牌桶键（scope 如端点模板，key 如 user_id）。 */
    public static String rateLimit(String scope, String key) {
        return RATE_LIMIT_PREFIX + scope + ":" + key;
    }

    /** embedding 回源重建锁键（10s TTL）。 */
    public static String embeddingLock(String digest) {
        return EMBEDDING_LOCK_PREFIX + digest;
    }

    /** 幂等键占位 / 结果指针键。 */
    public static String idempotency(String key) {
        return IDEMPOTENCY_PREFIX + key;
    }

    /** 幂等键占位 / 结果指针键；传入 user_id 时按认证主体隔离。 */
    public static String idempotency(String key, String userId) {
        if (userId == null || userId.isEmpty()) {
            return IDEMPOTENCY_PREFIX + key;
        }
        return IDEMPOTENCY_PREFIX + userId + ":" + key;
    }
}
