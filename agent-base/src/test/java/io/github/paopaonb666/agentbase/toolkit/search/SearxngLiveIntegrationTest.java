package io.github.paopaonb666.agentbase.toolkit.search;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.paopaonb666.agentbase.core.config.Settings;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * P0-4 SearXNG 真实联调：需要本地 SearXNG 实例（{@code SEARXNG_BASE_URL}，
 * 由 {@code scripts/drills/searxng_live.py} 启动容器后注入）；未设置时按假设
 * 跳过，{@code REQUIRE_SEARXNG_IT=true} 或 CI 下失败。
 *
 * <p>覆盖：真实实例 JSON 搜索（解析/结果数量/WebSearchTool 路径）、
 * 本地 HTTP stub 上的 500 错误映射、请求超时、坏 JSON、以及主引擎失败后
 * 的降级切换（FallbackSearchManager）。设置 {@code SEARXNG_EVIDENCE_OUT}
 * 时输出脱敏 JSON 证据。
 */
class SearxngLiveIntegrationTest {

    private static final Logger LOG = LoggerFactory.getLogger(SearxngLiveIntegrationTest.class);
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private static void writeEvidence(Map<String, Object> evidence) {
        String out = System.getenv("SEARXNG_EVIDENCE_OUT");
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
            LOG.warn("searxng drill evidence write failed: {}", e.getMessage());
        }
    }

    @Test
    void searxngLiveJsonSearchErrorMappingTimeoutAndFallback() throws Exception {
        String baseUrl = System.getenv("SEARXNG_BASE_URL");
        if (baseUrl == null || baseUrl.isBlank()) {
            String message = "SEARXNG_BASE_URL 未设置；需要本地 SearXNG 实例（scripts/drills/searxng_live.py）";
            if ("true".equalsIgnoreCase(System.getenv("REQUIRE_SEARXNG_IT"))
                    || "true".equalsIgnoreCase(System.getenv("CI"))) {
                fail(message);
            }
            Assumptions.assumeTrue(false, message);
        }
        baseUrl = baseUrl.strip().replaceAll("/+$", "");

        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("drill", "searxng-live");
        evidence.put("started_at", Instant.now().toString());
        evidence.put("status", "failed");
        evidence.put("base_url", baseUrl);

        long started = System.nanoTime();
        try {
            SearxngEngine live = new SearxngEngine(baseUrl, "", 10.0);
            long liveStarted = System.nanoTime();
            List<SearchResult> liveResults = live.search("agent-base", 5);
            long liveMs = Math.round((System.nanoTime() - liveStarted) / 1_000_000.0);
            evidence.put("live_http_ok", true);
            evidence.put("live_latency_ms", liveMs);
            evidence.put("live_result_count", liveResults.size());
            assertNotNull(liveResults, "SearXNG results");
            assertFalse(liveResults.isEmpty(), "SearXNG 真实实例应返回至少 1 条结果（query=agent-base）");
            SearchResult first = liveResults.get(0);
            assertEquals("searxng", first.engine(), "结果引擎标记");
            assertFalse(first.title().isBlank(), "结果标题非空");
            assertFalse(first.url().isBlank(), "结果 URL 非空");
            assertTrue(liveResults.size() <= 5, "max_results 上限生效");

            // WebSearchTool 真实路径（Settings → Engines → FallbackSearchManager → 格式化）
            Settings settings = Settings.load(Map.of(
                    "SEARCH_ENGINE_PRIORITY", "searxng",
                    "SEARXNG_BASE_URL", baseUrl,
                    "SEARCH_TIMEOUT_SECONDS", "10"), null);
            assertTrue(WebSearchTool.available(settings), "配置 SEARXNG_BASE_URL 后 web_search 应可用");
            WebSearchTool tool = WebSearchTool.build(settings);
            long toolStarted = System.nanoTime();
            String toolOutput = tool.call("{\"query\":\"agent-base\",\"max_results\":3}", null);
            evidence.put("web_search_tool_ms", Math.round((System.nanoTime() - toolStarted) / 1_000_000.0));
            assertNotNull(toolOutput, "web_search 输出");
            assertFalse(toolOutput.isBlank(), "web_search 输出非空");
            assertFalse(toolOutput.equals(WebSearchTool.EMPTY_RESULT_GUIDANCE),
                    "真实 SearXNG 应返回非空结果");
            evidence.put("web_search_tool_ok", true);

            // 本地 HTTP stub：错误映射 / 超时 / 坏 JSON / 降级切换
            HttpServer stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            stub.setExecutor(Executors.newCachedThreadPool());
            stub.createContext("/primary/search", exchange -> {
                respond(exchange, 500, "{\"error\":\"drill\"}");
            });
            stub.createContext("/fallback/search", exchange -> {
                respond(exchange, 200, "{\"results\":[{\"title\":\"fallback result\","
                        + "\"url\":\"https://example.invalid/fallback\",\"content\":\"snippet\"}]}");
            });
            stub.createContext("/slow/search", exchange -> {
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                respond(exchange, 200, "{\"results\":[]}");
            });
            stub.createContext("/badjson/search", exchange -> {
                respond(exchange, 200, "not-json");
            });
            stub.start();
            try {
                int port = stub.getAddress().getPort();
                String stubBase = "http://127.0.0.1:" + port;

                IOException http500 = assertThrows(IOException.class,
                        () -> new SearxngEngine(stubBase + "/primary", "", 2.0).search("q", 3));
                assertTrue(String.valueOf(http500.getMessage()).contains("SearXNG HTTP 500"),
                        "500 映射: " + http500.getMessage());
                evidence.put("error_500_mapped", true);

                Exception timeout = assertThrows(Exception.class,
                        () -> new SearxngEngine(stubBase + "/slow", "", 0.4).search("q", 3));
                assertTrue(timeout instanceof HttpTimeoutException
                                || String.valueOf(timeout.getMessage()).toLowerCase().contains("timed out"),
                        "超时映射: " + timeout);
                evidence.put("timeout_mapped", true);

                Exception badJson = assertThrows(Exception.class,
                        () -> new SearxngEngine(stubBase + "/badjson", "", 2.0).search("q", 3));
                assertNotNull(badJson.getMessage(), "坏 JSON 异常");
                evidence.put("bad_json_rejected", true);

                FallbackSearchManager manager = new FallbackSearchManager(List.of(
                        new SearxngEngine(stubBase + "/primary", "", 2.0),
                        new SearxngEngine(stubBase + "/fallback", "", 2.0)));
                List<SearchResult> switched = manager.search("switch", 3);
                assertEquals(1, switched.size(), "降级到 fallback 引擎");
                assertEquals("fallback result", switched.get(0).title(), "fallback 结果标题");
                assertEquals("https://example.invalid/fallback", switched.get(0).url(), "fallback 结果 URL");
                evidence.put("engine_fallback_switched", true);
            } finally {
                stub.stop(0);
            }
            evidence.put("elapsed_ms", Math.round((System.nanoTime() - started) / 1_000_000.0));
            evidence.put("status", "passed");
            evidence.put("finished_at", Instant.now().toString());
        } finally {
            writeEvidence(evidence);
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
