package io.github.paopaonb666.agentbase.toolkit.search;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** DuckDuckGo HTML 端点引擎（无 API key；作为降级引擎，解析不稳定时可关闭）。 */
public final class DuckDuckGoHtmlEngine implements SearchEngine {

    public static final String NAME = "duckduckgo";
    private static final Pattern RESULT = Pattern.compile(
            "<a[^>]+class=\"result__a\"[^>]+href=\"([^\"]+)\"[^>]*>(.*?)</a>.*?<a[^>]+class=\"result__snippet\"[^>]*>(.*?)</a>",
            Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern TAGS = Pattern.compile("<[^>]+>");

    private final Duration timeout;
    private final HttpClient http;
    private final URI endpoint;

    public DuckDuckGoHtmlEngine(double timeoutSeconds) {
        this(timeoutSeconds, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(), null);
    }

    public DuckDuckGoHtmlEngine(double timeoutSeconds, HttpClient http, URI endpoint) {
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
        URI uri = endpoint != null ? endpoint : URI.create(
                "https://html.duckduckgo.com/html/?q="
                        + URLEncoder.encode(query, StandardCharsets.UTF_8));
        HttpRequest req = HttpRequest.newBuilder(uri).timeout(effective)
                .header("User-Agent", "Mozilla/5.0 (compatible; agent-base/0.6)")
                .GET().build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("DuckDuckGo HTTP " + resp.statusCode());
        }
        List<SearchResult> out = new ArrayList<>();
        Matcher m = RESULT.matcher(resp.body());
        int pos = 0;
        while (m.find() && out.size() < maxResults) {
            pos++;
            String url = decodeUrl(m.group(1));
            String title = strip(m.group(2));
            String snippet = strip(m.group(3));
            out.add(new SearchResult(title, url, snippet, pos, NAME));
        }
        return out;
    }

    private static String decodeUrl(String raw) {
        String url = raw;
        int idx = url.indexOf("uddg=");
        if (idx >= 0) {
            String enc = url.substring(idx + 5);
            int amp = enc.indexOf('&');
            if (amp >= 0) enc = enc.substring(0, amp);
            url = URLDecoder.decode(enc, StandardCharsets.UTF_8);
        }
        if (url.startsWith("//")) {
            url = "https:" + url;
        }
        return url;
    }

    private static String strip(String html) {
        String text = TAGS.matcher(html).replaceAll("");
        return text.replace("&amp;", "&").replace("&quot;", "\"").replace("&#x27;", "'")
                .replace("&lt;", "<").replace("&gt;", ">").strip();
    }
}
