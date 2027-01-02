package io.github.paopaonb666.agentbase.toolkit.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.tools.AgentTool;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * P0-4 MCP 真实 stdio 联调：用 {@code scripts/drills/mcp_stdio_server.py}
 * （Python 标准库、确定性、无外网依赖）拉起真实子进程，经
 * {@code MCP_ENABLED=true + MCP_SERVERS_JSON} 走完整装配路径，验证
 * stdio 握手、tools/list、tools/call、isError 归一、进程崩溃检测与惰性重连。
 *
 * <p>本机无 Python 时按假设跳过（{@code REQUIRE_MCP_DRILL_IT=true} 或 CI
 * 下失败）；设置 {@code MCP_DRILL_EVIDENCE_OUT} 时输出脱敏 JSON 证据。
 */
class McpStdioLiveIntegrationTest {

    private static final Logger LOG = LoggerFactory.getLogger(McpStdioLiveIntegrationTest.class);
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isEmpty() ? fallback : value;
    }

    private static String findPython() {
        List<String> candidates = new ArrayList<>();
        String explicit = System.getenv("MCP_DRILL_PYTHON");
        if (explicit != null && !explicit.isBlank()) {
            candidates.add(explicit);
        }
        candidates.add("python");
        candidates.add("python3");
        for (String candidate : candidates) {
            try {
                Process process = new ProcessBuilder(candidate, "--version").redirectErrorStream(true).start();
                if (process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0) {
                    return candidate;
                }
            } catch (Exception ignored) {
                // 尝试下一个候选
            }
        }
        return null;
    }

    private static Path findServerScript() {
        String explicit = System.getenv("MCP_DRILL_SERVER_SCRIPT");
        if (explicit != null && !explicit.isBlank()) {
            Path path = Path.of(explicit).toAbsolutePath().normalize();
            return Files.isRegularFile(path) ? path : null;
        }
        Path userDir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        List<Path> candidates = List.of(
                userDir.resolve("../scripts/drills/mcp_stdio_server.py"),
                userDir.resolve("scripts/drills/mcp_stdio_server.py"),
                userDir.resolve("../../scripts/drills/mcp_stdio_server.py"));
        for (Path candidate : candidates) {
            Path normalized = candidate.normalize();
            if (Files.isRegularFile(normalized)) {
                return normalized;
            }
        }
        return null;
    }

    private static String pythonVersion(String python) {
        try {
            Process process = new ProcessBuilder(python, "--version").redirectErrorStream(true).start();
            String output;
            try (InputStream in = process.getInputStream()) {
                output = new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
            }
            process.waitFor(5, TimeUnit.SECONDS);
            return output;
        } catch (Exception e) {
            return "unknown";
        }
    }

    private static void writeEvidence(Map<String, Object> evidence) {
        String out = System.getenv("MCP_DRILL_EVIDENCE_OUT");
        if (out == null || out.isBlank()) {
            return;
        }
        try {
            Path path = Path.of(out);
            if (path.getParent() != null) {
                Files.createDirectories(path.getParent());
            }
            Files.writeString(path, MAPPER.writeValueAsString(evidence) + "\n", StandardCharsets.UTF_8);
        } catch (Exception e) {
            LOG.warn("mcp drill evidence write failed: {}", e.getMessage());
        }
    }

    @Test
    void stdioHandshakeToolsCallAndReconnectAfterCrash() throws Exception {
        String python = findPython();
        Path script = findServerScript();
        if (python == null || script == null) {
            String message = "MCP stdio 演练前置缺失：python=" + python + " script=" + script;
            if ("true".equalsIgnoreCase(System.getenv("REQUIRE_MCP_DRILL_IT"))
                    || "true".equalsIgnoreCase(System.getenv("CI"))) {
                fail(message);
            }
            Assumptions.assumeTrue(false, message);
        }

        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("drill", "mcp-stdio-live");
        evidence.put("started_at", Instant.now().toString());
        evidence.put("status", "failed");
        evidence.put("python_version", pythonVersion(python));
        evidence.put("server_script", "scripts/drills/mcp_stdio_server.py");

        Map<String, Object> serverConfig = new LinkedHashMap<>();
        serverConfig.put("transport", "stdio");
        serverConfig.put("command", python);
        serverConfig.put("args", List.of(script.toString()));
        serverConfig.put("timeout_seconds", 5.0);
        String serversJson = MAPPER.writeValueAsString(Map.of("drill", serverConfig));

        Settings settings = Settings.load(Map.of(
                "MCP_ENABLED", "true",
                "MCP_SERVERS_JSON", serversJson), null);

        long started = System.nanoTime();
        try (McpSources.McpAssembly assembly = McpSources.load(settings)) {
            List<String> toolNames = assembly.tools().stream().map(AgentTool::name).sorted().toList();
            evidence.put("tool_names", toolNames);
            assertTrue(toolNames.containsAll(List.of("drill_echo", "drill_add", "drill_fail", "drill_crash")),
                    "tools/list 应包含演练工具: " + toolNames);
            assertTrue(assembly.health().getOrDefault("drill", false), "装配后 drill server 应 connected");

            AgentTool echo = assembly.tools().stream()
                    .filter(t -> "drill_echo".equals(t.name())).findFirst().orElseThrow();
            AgentTool add = assembly.tools().stream()
                    .filter(t -> "drill_add".equals(t.name())).findFirst().orElseThrow();
            AgentTool failTool = assembly.tools().stream()
                    .filter(t -> "drill_fail".equals(t.name())).findFirst().orElseThrow();

            String echoResult = echo.call("{\"text\":\"hello-mcp\"}", null);
            assertEquals("echo:hello-mcp", echoResult, "tools/call echo");
            evidence.put("echo_ok", true);

            String addResult = add.call("{\"a\":2,\"b\":3}", null);
            assertEquals("sum:5", addResult, "tools/call add");
            evidence.put("add_ok", true);

            IllegalStateException toolError = assertThrows(IllegalStateException.class,
                    () -> failTool.call("{}", null));
            assertTrue(String.valueOf(toolError.getMessage()).contains("drill failure"),
                    "isError 结果应抛出 server 文本: " + toolError.getMessage());
            evidence.put("error_result_normalized", true);

            McpClient client = assembly.servers().get("drill");
            assertNotNull(client, "drill client");
            ObjectNode crashArgs = MAPPER.createObjectNode();
            long crashStarted = System.nanoTime();
            assertThrows(McpException.class, () -> client.callTool("crash", crashArgs, 1.0),
                    "crash 工具应导致请求超时失败");
            evidence.put("crash_call_ms", Math.round((System.nanoTime() - crashStarted) / 1_000_000.0));

            long deadline = System.currentTimeMillis() + 5000;
            while (client.connected() && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            boolean disconnected = !client.connected();
            evidence.put("disconnected_after_crash", disconnected);
            assertTrue(disconnected, "server 进程退出后 connected() 应翻转为 false");
            assertFalse(assembly.health().getOrDefault("drill", true),
                    "assembly.health() 应反映断开");

            String recovered = echo.call("{\"text\":\"after-crash\"}", null);
            assertEquals("echo:after-crash", recovered, "惰性重连后的 tools/call");
            assertTrue(client.connected(), "重连后 connected() 应恢复 true");
            assertTrue(assembly.health().getOrDefault("drill", false), "health 应恢复 true");
            evidence.put("reconnect_ok", true);
        }
        evidence.put("elapsed_ms", Math.round((System.nanoTime() - started) / 1_000_000.0));
        evidence.put("status", "passed");
        evidence.put("finished_at", Instant.now().toString());
        writeEvidence(evidence);
    }
}
