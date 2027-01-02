package io.github.paopaonb666.agentbase.toolkit.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** SearXNG JSON API 引擎（自建/公共实例；SEARXNG_BASE_URL 配置）。 */
public final class SearxngEngine implements SearchEngine {

    public static final String NAME = "searxng";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final String baseUrl;
    private final String apiKey;
    private final Duration timeout;
    private final HttpClient http;
    private final URI endpoint;

    public SearxngEngine(String baseUrl, String apiKey, double timeoutSeconds) {
        this(baseUrl, apiKey, timeoutSeconds, HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10)).build(), null);
    }

    public SearxngEngine(String baseUrl, String apiKey, double timeoutSeconds,
                         HttpClient http, URI endpoint) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.strip();
        this.apiKey = apiKey == null ? "" : apiKey.strip();
        this.timeout = Duration.ofMillis((long) (timeoutSeconds * 1000));
        this.http = http;
        this.endpoint = endpoint;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public List<SearchResult> search(String query, int maxResults) throws Exception {
        return search(query, maxResults, timeout.toSeconds());
    }

    @Override
    public List<SearchResult> search(String query, int maxResults, double budgetSeconds) throws Exception {
        Duration effective = budgetSeconds > 0
                && Duration.ofMillis((long) (budgetSeconds * 1000)).compareTo(timeout) < 0
                ? Duration.ofMillis((long) (budgetSeconds * 1000)) : timeout;
        URI uri = endpoint != null ? endpoint : URI.create(baseUrl.replaceAll("/+$", "")
                + "/search?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8) + "&format=json");
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(effective)
                .header("Accept", "application/json");
        if (!apiKey.isEmpty()) {
            b.header("Authorization", "Bearer " + apiKey);
        }
        HttpResponse<String> resp = http.send(b.GET().build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("SearXNG HTTP " + resp.statusCode());
        }
        JsonNode root = MAPPER.readTree(resp.body());
        List<SearchResult> out = new ArrayList<>();
        JsonNode items = root.path("results");
        for (int i = 0; i < items.size() && out.size() < maxResults; i++) {
            JsonNode r = items.get(i);
            out.add(new SearchResult(r.path("title").asText(""), r.path("url").asText(""),
                    r.path("content").asText(""), i + 1, NAME));
        }
        return out;
    }
}
