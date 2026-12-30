package io.github.paopaonb666.agentbase.extensions.redissvc;

/**
 * Redis 共享状态服务（ADR-012 Java 对等移植）：带键前缀的原语面。
 *
 * <p>Redis 在基座里承载的是<b>治理状态外置</b>（成本/预算计数、nonce 防重放、
 * 分布式锁、注入快照缓存、SSE 事件镜像），不是对话或记忆的持久化后端。
 * {@code REDIS_ENABLED=false} 时本接口不会被装配（{@code AgentRuntime.redis()}
 * 为 {@code null}），上述能力全部回退进程内实现（单进程口径，与未移植前行为
 * 一致）。
 *
 * <p>设计说明（对齐 Python {@code extensions/redissvc.py}）：
 *
 * <ul>
 *   <li><b>依赖收敛</b>：基座各处与记忆模块只依赖本接口的原语面，不直接触碰
 *       Lettuce 客户端——测试用手写 fake（{@code FakeRedisService}）替换；</li>
 *   <li><b>键前缀</b>：所有键与频道自动拼接 {@code REDIS_KEY_PREFIX}（默认
 *       {@code agent_base:}），同一实例上多应用共享时互不踩踏；调用方使用
 *       不带前缀的逻辑键名；</li>
 *   <li><b>命令超时</b>：{@code REDIS_SOCKET_TIMEOUT_SECONDS} 作用于全部命令——
 *       治理路径（预算门 / nonce 校验）绝不因 Redis 慢而拖垮请求；</li>
 *   <li><b>启用即承诺</b>：{@link RedisServices#build} 握手（ping）失败即抛
 *       {@link RedisServiceError}（启动 fail-fast），绝不静默降级成"假共享"。</li>
 * </ul>
 *
 * <p>线程模型：Java 侧是同步线程模型（对应 Python asyncio），实现基于 Lettuce
 * 同步命令——共享命令连接线程安全，订阅走独立 Pub/Sub 连接。
 */
public interface RedisService extends AutoCloseable {

    /** Redis 已启用但不可达/装配失败（启用即承诺，启动 fail-fast）。 */
    class RedisServiceError extends RuntimeException {
        public RedisServiceError(String message) { super(message); }
        public RedisServiceError(String message, Throwable cause) { super(message, cause); }
    }

    /**
     * Pub/Sub 订阅连接数达上限（{@code REDIS_POOL_MAX_CONNECTIONS} 语义映射
     * ——每个订阅独占一条常驻连接）。调用方（/events 观察端点）映射 429，
     * 让客户端按 SSE 惯例退避重连。
     */
    class SubscriptionLimitException extends RuntimeException {
        public SubscriptionLimitException(String message) { super(message); }
    }

    /** 握手探活（/health 与装配复用）。 */
    void ping();

    // ── 字符串原语 ──────────────────────────────────────────────────

    /** {@code GET}：键不存在返回 {@code null}。 */
    String get(String key);

    /** {@code SET key value EX ttl}。 */
    void setEx(String key, String value, long ttlSeconds);

    /** {@code SET key value NX EX ttl}：键不存在才写入（nonce/抢锁语义）。 */
    boolean setNx(String key, String value, long ttlSeconds);

    /** {@code DEL}：返回实际删除的键数。 */
    long delete(String... keys);

    /**
     * 删除匹配 {@code <prefix>*} 的全部键（SCAN，不用 KEYS）——快照缓存
     * purge 按前缀清理（对齐 Python {@code delete_prefix}）。
     */
    long deletePrefix(String prefix);

    /** {@code INCRBYFLOAT}：返回累加后的值（成本计数原语）。 */
    double incrByFloat(String key, double amount);

    /** {@code EXPIRE}：刷新键 TTL。 */
    void expire(String key, long ttlSeconds);

    /**
     * {@code INCRBYFLOAT + EXPIRE} 合并投递（单次 pipeline write）：成本
     * 计数器的日/月键累加原语。两命令合并成一次网络投递——计数路径崩溃
     * 窗口不会留下「累加了但无 TTL」的永生键（Python 侧分两条调用的
     * 非原子窗口在 Java 侧实现直接规避）。
     */
    void incrByFloatWithTtl(String key, double amount, long ttlSeconds);

    // ── Pub/Sub ─────────────────────────────────────────────────────

    /**
     * 发布消息到频道（返回接收到的订阅者数）；频道同样拼接前缀。
     */
    long publish(String channel, String message);

    /**
     * 订阅频道；消费者经 {@link PubSubSubscription#nextMessage} 逐条拉取
     * （对齐 Python {@code pubsub_messages} 的带超时轮询——连接级超时不会
     * 打断空闲订阅，外层取消/关闭也能及时生效）。多 worker 的 SSE 事件
     * 镜像消费面。
     */
    PubSubSubscription subscribe(String channel);

    /** 订阅句柄：阻塞拉取（超时返回 {@code null}）+ 关闭退订。 */
    interface PubSubSubscription extends AutoCloseable {

        /**
         * 阻塞等待下一条消息；{@code timeoutSeconds} 内无消息返回
         * {@code null}（调用方据此做心跳/退订检查）。
         */
        String nextMessage(long timeoutSeconds);

        /** 退订并释放连接（幂等）。 */
        @Override
        void close();
    }

    // ── 分布式锁 ────────────────────────────────────────────────────

    /**
     * {@code SET NX PX} + 持有者 token；{@code acquireTimeoutSeconds} 内未抢到
     * 返回 {@code null}（由调用方决定跳过还是放弃）。TTL 兜底持有者崩溃后的
     * 死锁。
     *
     * @return 锁 token（释放时凭据）；未抢到为 {@code null}
     */
    String acquireLock(String key, long ttlSeconds, double acquireTimeoutSeconds);

    /**
     * 续租锁（compare-and-expire）：token 匹配才刷新 TTL；锁已易主返回
     * false（调用方据此感知接手并停手）。对齐 Python {@code renew_lock}。
     */
    boolean renewLock(String key, String token, long ttlSeconds);

    /**
     * 释放锁（compare-and-delete）；token 不匹配（锁已易主/TTL 过期后被
     * 他人抢到）不删除——防止误删他人锁。
     */
    boolean releaseLock(String key, String token);

    // ── 限流 / pipeline（WP1 条目 29/37） ────────────────────────────

    /**
     * 令牌桶原子判定（Lua）：按时间连续补充令牌，返回 true 放行、false 拒绝。
     *
     * @param key           逻辑键（已含 rl: 前缀）
     * @param ratePerSecond 每秒补充速率
     * @param burst         桶容量
     * @param nowSeconds    当前时间（秒，浮点）
     * @param ttlSeconds    键 TTL（秒）
     */
    boolean rateLimitAllow(String key, double ratePerSecond, int burst,
                           double nowSeconds, long ttlSeconds);

    // ── Redis Stream（W4 Run 实时流桥，非持久传输） ────────────────────

    /** Stream 条目（id + fields）。 */
    record StreamEntry(String id, java.util.Map<String, String> fields) {
    }

    /** XADD：追加条目并设置 MAXLEN ~ maxLen 与 EXPIRE；默认实现不支持。 */
    default String xadd(String key, java.util.Map<String, String> fields, int maxLen,
                        long expireSeconds) {
        throw new UnsupportedOperationException("xadd not supported");
    }

    /** XREAD：从 afterId（含 0-0 起点）读取至多 count 条，阻塞至多 blockMillis；默认不支持。 */
    default java.util.List<StreamEntry> xread(String key, String afterId, int count,
                                              long blockMillis) {
        throw new UnsupportedOperationException("xread not supported");
    }

    // ── Redis ZSET（W4 SSE 每用户订阅配额，多实例） ──────────────────

    /**
     * 原子清理过期成员、检查上限并加入新 token（ZREMRANGEBYSCORE +
     * ZCARD + ZADD + EXPIRE）；返回 true 表示取得配额。默认实现不支持。
     */
    default boolean sseAcquire(String key, String token, long nowMillis,
                               long expiresAtMillis, int maxPerUser, long keyTtlSeconds) {
        throw new UnsupportedOperationException("sseAcquire not supported");
    }

    /** 刷新 token 到期分（连接 ping 续期）；默认不支持。 */
    default void sseRefresh(String key, String token, long expiresAtMillis, long keyTtlSeconds) {
        throw new UnsupportedOperationException("sseRefresh not supported");
    }

    /** 释放 token（ZREM）；默认不支持。 */
    default void sseRelease(String key, String token) {
        throw new UnsupportedOperationException("sseRelease not supported");
    }

    /** 返回命令合并管道：多次往返合并为一次 execute。 */
    RedisPipeline pipeline();

    /** 管道句柄：键自动拼接前缀，execute 返回按命令顺序的结果列表。 */
    interface RedisPipeline {
        RedisPipeline get(String key);

        RedisPipeline setEx(String key, String value, long ttlSeconds);

        RedisPipeline setNx(String key, String value, long ttlSeconds);

        RedisPipeline delete(String... keys);

        java.util.List<Object> execute();
    }

    /** 释放连接（幂等；未启用时 {@code AgentRuntime.close} 不调用）。 */
    @Override
    void close();
}
