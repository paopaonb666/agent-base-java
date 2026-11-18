package io.github.paopaonb666.agentbase.core.storage.tree;

/**
 * 树写锁的分布式锁原语面（对应 Python 侧 tree.py 对 redis 参数的鸭子类型
 * 依赖）：Redis 在场时由 {@code RedisService} 实现（多 worker 串行），缺席
 * 时调用方退化进程内锁——本接口让 core 的树代码不依赖 Redis 类型，测试用
 * 手写 fake 替换（与 Python 消费方只依赖原语面的依赖收敛一致）。
 */
public interface TreeLockPort {

    /**
     * 抢锁：{@code SET NX PX} + 持有者 token；{@code acquireTimeoutSeconds}
     * 内未抢到返回 null（由调用方决定跳过还是放弃）。TTL 兜底持有者崩溃。
     */
    String acquireLock(String key, int ttlSeconds, double acquireTimeoutSeconds);

    /** 释放锁（compare-and-delete）；token 不匹配（锁已易主）不删除。 */
    boolean releaseLock(String key, String token);
}
