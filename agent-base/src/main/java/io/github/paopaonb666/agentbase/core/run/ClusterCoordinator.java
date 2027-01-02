package io.github.paopaonb666.agentbase.core.run;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 多实例角色协调（单进程参考实现）：maintenance/relay leader 租约。
 * 生产可替换为 Redis SET NX PX/Lua 实现；同 JVM 测试与单机部署可直接使用。
 */
public final class ClusterCoordinator {

    private record Lease(String owner, long expiresAtMillis) {}

    private final Map<String, Lease> leases = new ConcurrentHashMap<>();

    public synchronized boolean tryAcquire(String role, String instanceId, int ttlSeconds) {
        long now = System.currentTimeMillis();
        Lease current = leases.get(role);
        if (current != null && current.expiresAtMillis() > now
                && !current.owner().equals(instanceId)) {
            return false;
        }
        leases.put(role, new Lease(instanceId, now + Math.max(1, ttlSeconds) * 1000L));
        return true;
    }

    public synchronized boolean isLeader(String role, String instanceId) {
        Lease current = leases.get(role);
        return current != null && current.owner().equals(instanceId)
                && current.expiresAtMillis() > System.currentTimeMillis();
    }

    public synchronized void release(String role, String instanceId) {
        Lease current = leases.get(role);
        if (current != null && current.owner().equals(instanceId)) {
            leases.remove(role);
        }
    }
}
