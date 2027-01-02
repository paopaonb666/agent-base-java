package io.github.paopaonb666.agentbase.toolkit.search;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * P0-4 DuckDuckGo 真实搜索探测：仅当 {@code DDG_LIVE=true} 时执行一次真实
 * {@code https://html.duckduckgo.com/html/} 查询，记录状态码/延迟/结果数量
 * 或限流/验证码/网络错误原因（不伪造成功，不因外部限流把测试判失败）。
 * 解析逻辑由既有 {@code SearchToolTest} 本地 stub 单测兜底。
 *
 * <p>设置 {@code DDG_EVIDENCE_OUT} 时输出脱敏 JSON 证据。
 */
class DuckDuckGoLiveIntegrationTest {

    private static final Logger LOG = LoggerFactory.getLogger(DuckDuckGoLiveIntegrationTest.class);
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private static void writeEvidence(Map<String, Object> evidence) {
        String out = System.getenv("DDG_EVIDENCE_OUT");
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
            LOG.warn("duckduckgo drill evidence write failed: {}", e.getMessage());
        }
    }

    @Test
    void duckDuckGoHtmlLiveProbe() {
        Assumptions.assumeTrue("true".equalsIgnoreCase(System.getenv("DDG_LIVE")),
                "DDG_LIVE=true 时才执行真实 DuckDuckGo 探测");

        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("drill", "duckduckgo-live");
        evidence.put("started_at", Instant.now().toString());
        evidence.put("endpoint", "https://html.duckduckgo.com/html/");
        evidence.put("query", "agent-base");

        long started = System.nanoTime();
        try {
            List<SearchResult> results = new DuckDuckGoHtmlEngine(8.0).search("agent-base", 5);
            evidence.put("latency_ms", Math.round((System.nanoTime() - started) / 1_000_000.0));
            evidence.put("result_count", results.size());
            if (results.isEmpty()) {
                evidence.put("status", "empty");
                evidence.put("detail", "HTTP 2xx 但未解析到结果（可能为验证码/反爬页面）");
            } else {
                SearchResult first = results.get(0);
                evidence.put("status", "passed");
                evidence.put("first_engine", first.engine());
                evidence.put("first_host", hostOf(first.url()));
                evidence.put("first_title_present", !first.title().isBlank());
                evidence.put("first_url_present", !first.url().isBlank());
            }
        } catch (Exception e) {
            evidence.put("latency_ms", Math.round((System.nanoTime() - started) / 1_000_000.0));
            evidence.put("status", "blocked_or_error");
            evidence.put("error_class", e.getClass().getSimpleName());
            evidence.put("error", String.valueOf(e.getMessage()));
            evidence.put("result_count", 0);
            // 外部限流/验证码/网络阻断属于环境结果：如实记录，不伪造成功也不判失败
            LOG.warn("DuckDuckGo live probe blocked/error: {} {}", e.getClass().getSimpleName(), e.getMessage());
        } finally {
            evidence.put("finished_at", Instant.now().toString());
            writeEvidence(evidence);
        }
        String status = String.valueOf(evidence.get("status"));
        if ("passed".equals(status)) {
            assertTrue((Integer) evidence.get("result_count") > 0, "result count");
        } else {
            assertTrue(evidence.containsKey("status"), "status recorded");
        }
    }

    private static void assertTrue(boolean condition, String message) {
        org.junit.jupiter.api.Assertions.assertTrue(condition, message);
    }

    private static String hostOf(String url) {
        try {
            return URI.create(url).getHost();
        } catch (Exception e) {
            return "invalid";
        }
    }
}
