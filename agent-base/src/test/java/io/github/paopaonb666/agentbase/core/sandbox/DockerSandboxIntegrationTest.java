package io.github.paopaonb666.agentbase.core.sandbox;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P1-3 DockerSandbox 真实执行集成测试（需 Docker 与 python:3.12-alpine 镜像）：
 * 非 root、只读根文件系统、默认无网络、超时强杀。默认跳过，设置
 * {@code DOCKER_SANDBOX_IT=true} 启用。
 */
@EnabledIfEnvironmentVariable(named = "DOCKER_SANDBOX_IT", matches = "true")
class DockerSandboxIntegrationTest {

    private static SandboxResult run(String code, double timeout, boolean network) {
        DockerSandbox sandbox = new DockerSandbox("python:3.12-alpine");
        SandboxRequest request = new SandboxRequest(
                "t1", "r1", "python_repl",
                List.of("python", "-I", "-c", code), null,
                timeout, 128, 0.5, network, true, Map.of());
        return sandbox.execute(request);
    }

    @Test
    void executesAsNonRootWithReadOnlyRootfs() {
        SandboxResult id = run("import os; print(os.getuid())", 20, false);
        assertTrue(id.ok(), id.stderr());
        assertEquals("65534", id.stdout().trim());

        SandboxResult write = run("""
                try:
                    open('/etc/agent-base-write-test', 'w').write('x')
                    print('WRITE_ALLOWED')
                except OSError:
                    print('READONLY_OK')
                """, 20, false);
        assertTrue(write.ok(), write.stderr());
        assertTrue(write.stdout().contains("READONLY_OK"), write.stdout());
        assertFalse(write.stdout().contains("WRITE_ALLOWED"));
    }

    @Test
    void networkIsDisabledByDefaultAndTimeoutKillsContainer() {
        SandboxResult net = run("""
                import socket
                try:
                    socket.create_connection(('1.1.1.1', 80), timeout=1)
                    print('NETWORK_OPEN')
                except Exception:
                    print('NETWORK_BLOCKED')
                """, 20, false);
        assertTrue(net.ok(), net.stderr());
        assertTrue(net.stdout().contains("NETWORK_BLOCKED"), net.stdout());

        SandboxResult timedOut = run("import time; time.sleep(5)", 1, false);
        assertTrue(timedOut.timedOut(), "超时必须强杀并返回 timedOut=true");
        assertEquals(-1, timedOut.exitCode());
    }
}
