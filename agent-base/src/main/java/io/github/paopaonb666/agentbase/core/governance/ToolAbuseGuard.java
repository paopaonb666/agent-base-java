package io.github.paopaonb666.agentbase.core.governance;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** 工具滥用防护：单 run 调用上限、全局每分钟调用上限与结果大小上限。 */
public final class ToolAbuseGuard {

    private final int maxCallsPerRun;
    private final int maxCallsPerMinute;
    private final int maxResultBytes;
    private final Map<String, AtomicInteger> runCounts = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> minuteCounts = new ConcurrentHashMap<>();

    public ToolAbuseGuard(int maxCallsPerRun, int maxCallsPerMinute, int maxResultBytes) {
        this.maxCallsPerRun = maxCallsPerRun;
        this.maxCallsPerMinute = maxCallsPerMinute;
        this.maxResultBytes = maxResultBytes;
    }

    public boolean allow(String runId, String toolName) {
        if (maxCallsPerRun > 0) {
            int n = runCounts.computeIfAbsent(runId == null ? "" : runId,
                    k -> new AtomicInteger()).incrementAndGet();
            if (n > maxCallsPerRun) {
                return false;
            }
        }
        if (maxCallsPerMinute > 0) {
            String bucket = (System.currentTimeMillis() / 60000) + ":" + toolName;
            int n = minuteCounts.computeIfAbsent(bucket, k -> new AtomicInteger()).incrementAndGet();
            if (n > maxCallsPerMinute) {
                return false;
            }
            if (minuteCounts.size() > 4096) {
                minuteCounts.clear();
            }
        }
        return true;
    }

    public String capResult(String result) {
        if (result == null || maxResultBytes <= 0) {
            return result;
        }
        if (result.length() <= maxResultBytes) {
            return result;
        }
        return result.substring(0, maxResultBytes) + "\n...[truncated]";
    }

    public int maxResultBytes() {
        return maxResultBytes;
    }
}
