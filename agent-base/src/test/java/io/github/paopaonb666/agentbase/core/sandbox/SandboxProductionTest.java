package io.github.paopaonb666.agentbase.core.sandbox;

import io.github.paopaonb666.agentbase.core.config.Settings;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P1-3 沙箱生产化：默认 noop 拒绝 EXEC；production 启用 python_repl 时
 * fail-fast 要求真实沙箱；process 超时/环境隔离；docker 逃逸防护参数。
 */
class SandboxProductionTest {

    private static SandboxRequest request(List<String> command, double timeout, Map<String, String> env) {
        return new SandboxRequest("t1", "r1", "python_repl", command, null,
                timeout, 128, 0.5, false, true, env);
    }

    private static Map<String, String> production(String... overrides) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("ENV", "production");
        env.put("LLM_API_KEY", "sk-test");
        env.put("MEMORY_AUTH_SECRET", "test-secret");
        env.put("RATE_LIMIT_PER_MINUTE", "60");
        env.put("CHECKPOINTER_BACKEND", "memory");
        env.put("AUTH_MODE", "hmac");
        env.put("TOOLKIT_ENABLED", "calculator");
        env.put("SANDBOX_PROVIDER", "noop");
        for (int i = 0; i + 1 < overrides.length; i += 2) {
            env.put(overrides[i], overrides[i + 1]);
        }
        return env;
    }

    @Test
    void settingsValidateSandboxProviderAndLimits() {
        assertThrows(Settings.SettingsError.class, () -> Settings.load(
                Map.of("ENV", "development", "SANDBOX_PROVIDER", "bogus"), null));
        assertThrows(Settings.SettingsError.class, () -> Settings.load(
                Map.of("ENV", "development", "SANDBOX_TIMEOUT_SECONDS", "-1"), null));
        assertThrows(Settings.SettingsError.class, () -> Settings.load(
                Map.of("ENV", "development", "SANDBOX_TIMEOUT_SECONDS", "NaN"), null));
        assertThrows(Settings.SettingsError.class, () -> Settings.load(
                Map.of("ENV", "development", "SANDBOX_MEMORY_MB", "0"), null));
        assertThrows(Settings.SettingsError.class, () -> Settings.load(
                Map.of("ENV", "development", "SANDBOX_CPUS", "0"), null));
        Settings ok = Settings.load(Map.of(
                "ENV", "development", "SANDBOX_PROVIDER", "docker",
                "SANDBOX_TIMEOUT_SECONDS", "5", "SANDBOX_MEMORY_MB", "64",
                "SANDBOX_CPUS", "0.25"), null);
        assertEquals("docker", ok.governance.sandboxProvider);
    }

    @Test
    void productionRejectsPythonReplWithoutRealSandbox() {
        Settings noop = Settings.load(production(
                "TOOLKIT_ENABLED", "python_repl", "SANDBOX_PROVIDER", "noop"), null);
        Settings.SettingsError error = assertThrows(Settings.SettingsError.class,
                noop::ensureProductionReady);
        assertTrue(error.getMessage().contains("python_repl"), error.getMessage());
        assertTrue(error.getMessage().contains("SANDBOX_PROVIDER"), error.getMessage());

        Settings process = Settings.load(production(
                "TOOLKIT_ENABLED", "python_repl", "SANDBOX_PROVIDER", "process"), null);
        process.ensureProductionReady();
        Settings docker = Settings.load(production(
                "TOOLKIT_ENABLED", "python_repl", "SANDBOX_PROVIDER", "docker"), null);
        docker.ensureProductionReady();
    }

    @Test
    void noopSandboxRejectsExec() {
        NoopSandbox sandbox = new NoopSandbox();
        assertFalse(sandbox.isolating());
        assertEquals("noop", sandbox.id());
        SandboxException error = assertThrows(SandboxException.class,
                () -> sandbox.execute(request(List.of("echo", "hi"), 5, Map.of())));
        assertTrue(error.getMessage().contains("拒绝执行"), error.getMessage());
    }

    @Test
    void processSandboxExecutesWithIsolatedEnvAndTimesOut() {
        boolean windows = System.getProperty("os.name", "")
                .toLowerCase(java.util.Locale.ROOT).contains("win");
        List<String> echo = windows
                ? List.of("cmd", "/c", "echo %SANDBOX_TEST_VALUE%")
                : List.of("sh", "-c", "echo \"$SANDBOX_TEST_VALUE\"");
        SandboxResult ok = new ProcessSandbox().execute(
                request(echo, 5, Map.of("SANDBOX_TEST_VALUE", "hello-sandbox")));
        assertTrue(ok.ok(), ok.stderr());
        assertTrue(ok.stdout().contains("hello-sandbox"), ok.stdout());

        List<String> sleep = windows
                ? List.of("cmd", "/c", "ping -n 5 127.0.0.1 > nul")
                : List.of("sleep", "5");
        SandboxResult timedOut = new ProcessSandbox().execute(request(sleep, 0.2, Map.of()));
        assertTrue(timedOut.timedOut(), "超时必须强杀并返回 timedOut=true");
        assertEquals(-1, timedOut.exitCode());
    }

    @Test
    void dockerSandboxBuildsHardenedCommand() {
        DockerSandbox sandbox = new DockerSandbox("python:3.12-alpine");
        List<String> cmd = sandbox.commandFor("sbx_test",
                request(List.of("python", "-c", "print(1)"), 10, Map.of("A", "B")));
        assertEquals("docker", cmd.get(0));
        assertEquals("run", cmd.get(1));
        assertTrue(cmd.contains("--rm"));
        assertEquals("none", cmd.get(cmd.indexOf("--network") + 1));
        assertTrue(cmd.contains("--read-only"));
        assertTrue(cmd.contains("--cap-drop=ALL"));
        assertTrue(cmd.contains("--security-opt=no-new-privileges:true"));
        assertTrue(cmd.contains("--ipc=none"));
        assertEquals("128m", cmd.get(cmd.indexOf("--memory") + 1));
        assertEquals("0.5", cmd.get(cmd.indexOf("--cpus") + 1));
        assertEquals("128", cmd.get(cmd.indexOf("--pids-limit") + 1));
        assertEquals("65534:65534", cmd.get(cmd.indexOf("--user") + 1));
        assertEquals("nofile=256:256", cmd.get(cmd.indexOf("--ulimit") + 1));
        assertTrue(cmd.stream().anyMatch(arg -> arg.startsWith("/tmp:") && arg.contains("noexec")
                && arg.contains("nosuid") && arg.contains("nodev")), cmd.toString());
        assertTrue(cmd.contains("A=B"));
        int imageAt = cmd.indexOf("python:3.12-alpine");
        assertTrue(imageAt > 0);
        assertEquals(List.of("python", "-c", "print(1)"), cmd.subList(imageAt + 1, cmd.size()));

        SandboxRequest network = new SandboxRequest("t1", "r1", "python_repl",
                List.of("true"), null, 10, 64, 0.25, true, false, Map.of());
        List<String> netCmd = sandbox.commandFor("sbx_net", network);
        assertEquals("bridge", netCmd.get(netCmd.indexOf("--network") + 1));
        assertFalse(netCmd.contains("--read-only"));
    }
}
