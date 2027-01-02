package io.github.paopaonb666.agentbase.core.sandbox;

import java.util.List;
import java.util.Map;

/** 沙箱执行请求；command 为 argv，不经过宿主 shell。 */
public record SandboxRequest(String tenantId, String runId, String toolName,
                             List<String> command, String workDir, double timeoutSeconds,
                             int memoryMb, double cpus, boolean networkEnabled,
                             boolean readOnlyFs, Map<String, String> env) {

    public SandboxRequest {
        command = command == null ? List.of() : List.copyOf(command);
        env = env == null ? Map.of() : Map.copyOf(env);
        timeoutSeconds = timeoutSeconds <= 0 ? 30.0 : timeoutSeconds;
        memoryMb = memoryMb <= 0 ? 256 : memoryMb;
        cpus = cpus <= 0 ? 1.0 : cpus;
    }
}
