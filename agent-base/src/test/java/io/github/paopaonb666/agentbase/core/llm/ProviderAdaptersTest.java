package io.github.paopaonb666.agentbase.core.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.TimeoutException;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import io.github.paopaonb666.agentbase.core.config.Settings;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ProviderAdaptersTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static ProviderRequest request(String provider, String baseUrl, String model) {
        return request(provider, baseUrl, model, Duration.ofSeconds(5), false,
                ModelRuntime.noopUsageSink());
    }

    private static ProviderRequest request(String provider, String baseUrl, String model,
                                           Duration timeout, boolean toolSafe,
                                           java.util.function.BiConsumer<String, TokenUsage> sink) {
        return new ProviderRequest(provider, baseUrl, "test-key", model,
                timeout, toolSafe, 4096, 0L, 1.0, sink, "main", null);
    }

    private static ToolSpecification calculatorTool() {
        return ToolSpecification.builder().name("calculator").description("calc")
                .parameters(JsonObjectSchema.builder().addStringProperty("expression").build())
                .build();
    }

    private static void writeSse(com.sun.net.httpserver.HttpExchange exchange, String... events)
            throws java.io.IOException {
        StringBuilder sb = new StringBuilder();
        for (String event : events) {
            sb.append(event).append("\n\n");
        }
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static <T extends Throwable> T findCause(Throwable error, Class<T> type) {
        Throwable current = error;
        while (current != null) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
            current = current.getCause();
        }
        return null;
    }

    @Test
    void anthropicAdapterTranslatesMessagesAndParsesResponse() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        AtomicReference<String> keyHeader = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/messages", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            keyHeader.set(exchange.getRequestHeaders().getFirst("x-api-key"));
            byte[] response = ("{\"content\":[{\"type\":\"text\",\"text\":\"hello from claude\"}],"
                    + "\"usage\":{\"input_tokens\":3,\"output_tokens\":2}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ModelRuntime runtime = ProviderRegistry.resolve("anthropic")
                    .build(request("anthropic", baseUrl, "claude-test"));
            AiMessage message = runtime.invoke(List.of(UserMessage.from("hi")));
            assertEquals("hello from claude", message.text());
            assertEquals("test-key", keyHeader.get());
            assertTrue(body.get().contains("\"model\":\"claude-test\""));
            assertTrue(body.get().contains("\"messages\""));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void geminiAdapterTranslatesMessagesAndParsesResponse() throws Exception {
        AtomicReference<String> path = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();
        AtomicReference<String> keyHeader = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            path.set(exchange.getRequestURI().getPath());
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            keyHeader.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
            byte[] response = ("{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"hello from gemini\"}]}}],"
                    + "\"usageMetadata\":{\"promptTokenCount\":4,\"candidatesTokenCount\":2}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1beta";
            ModelRuntime runtime = ProviderRegistry.resolve("gemini")
                    .build(request("gemini", baseUrl, "gemini-test"));
            AiMessage message = runtime.invoke(List.of(UserMessage.from("hi")));
            assertEquals("hello from gemini", message.text());
            assertEquals("test-key", keyHeader.get());
            assertTrue(path.get().endsWith("/models/gemini-test:generateContent"));
            assertTrue(body.get().contains("\"contents\""));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void anthropicContractSendsSystemToolsToolResultsAndUsage() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        AtomicReference<String> path = new AtomicReference<>();
        AtomicReference<String> keyHeader = new AtomicReference<>();
        AtomicReference<String> versionHeader = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            path.set(exchange.getRequestURI().getPath());
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            keyHeader.set(exchange.getRequestHeaders().getFirst("x-api-key"));
            versionHeader.set(exchange.getRequestHeaders().getFirst("anthropic-version"));
            byte[] response = ("{\"content\":[{\"type\":\"text\",\"text\":\"tool answer\"},"
                    + "{\"type\":\"tool_use\",\"id\":\"toolu_1\",\"name\":\"calculator\","
                    + "\"input\":{\"expression\":\"2+2\"}}],"
                    + "\"usage\":{\"input_tokens\":13,\"output_tokens\":5}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ModelRuntime runtime = ProviderRegistry.resolve("anthropic")
                    .build(request("anthropic", baseUrl, "claude-test"));
            List<ChatMessage> messages = List.of(
                    SystemMessage.from("you are helpful"),
                    UserMessage.from("what is 2+2"),
                    AiMessage.builder().text("let me calculate")
                            .toolExecutionRequests(List.of(ToolExecutionRequest.builder()
                                    .id("call_prev").name("calculator")
                                    .arguments("{\"expression\":\"1+1\"}").build()))
                            .build(),
                    ToolExecutionResultMessage.from("call_prev", "calculator", "2"),
                    UserMessage.from("continue"));
            ChatResponse response = runtime.chat().chat(ChatRequest.builder()
                    .messages(messages)
                    .parameters(ChatRequestParameters.builder()
                            .toolSpecifications(List.of(calculatorTool())).build())
                    .build());

            assertEquals("/v1/messages", path.get());
            assertEquals("test-key", keyHeader.get());
            assertEquals("2023-06-01", versionHeader.get());
            JsonNode sent = MAPPER.readTree(body.get());
            assertEquals("claude-test", sent.path("model").asText());
            assertEquals("you are helpful", sent.path("system").asText());
            assertEquals(4, sent.path("messages").size());
            assertEquals("user", sent.path("messages").get(0).path("role").asText());
            assertEquals("what is 2+2", sent.path("messages").get(0).path("content").asText());
            JsonNode assistantContent = sent.path("messages").get(1).path("content");
            assertEquals("assistant", sent.path("messages").get(1).path("role").asText());
            assertEquals("text", assistantContent.get(0).path("type").asText());
            assertEquals("tool_use", assistantContent.get(1).path("type").asText());
            assertEquals("call_prev", assistantContent.get(1).path("id").asText());
            assertEquals("calculator", assistantContent.get(1).path("name").asText());
            assertEquals("1+1", assistantContent.get(1).path("input").path("expression").asText());
            JsonNode toolResult = sent.path("messages").get(2).path("content").get(0);
            assertEquals("tool_result", toolResult.path("type").asText());
            assertEquals("call_prev", toolResult.path("tool_use_id").asText());
            assertEquals("2", toolResult.path("content").asText());
            assertEquals("calculator", sent.path("tools").get(0).path("name").asText());
            assertEquals("string", sent.path("tools").get(0).path("input_schema")
                    .path("properties").path("expression").path("type").asText());

            assertEquals("tool answer", response.aiMessage().text());
            assertEquals(1, response.aiMessage().toolExecutionRequests().size());
            ToolExecutionRequest tool = response.aiMessage().toolExecutionRequests().get(0);
            assertEquals("toolu_1", tool.id());
            assertEquals("calculator", tool.name());
            assertEquals("2+2", MAPPER.readTree(tool.arguments()).path("expression").asText());
            assertEquals(13, response.tokenUsage().inputTokenCount());
            assertEquals(5, response.tokenUsage().outputTokenCount());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void anthropicStreamingParsesSseTextToolUseAndUsage() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        AtomicReference<String> accept = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/messages", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            accept.set(exchange.getRequestHeaders().getFirst("Accept"));
            writeSse(exchange,
                    "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":9}}}",
                    "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}",
                    "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Hel\"}}",
                    "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"lo\"}}",
                    "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_9\",\"name\":\"calculator\"}}",
                    "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"expression\\\":\"}}",
                    "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"\\\"3+3\\\"}\"}}",
                    "event: message_delta\ndata: {\"type\":\"message_delta\",\"usage\":{\"output_tokens\":4}}",
                    "event: message_stop\ndata: {\"type\":\"message_stop\"}");
        });
        server.start();
        try {
            List<TokenUsage> usages = new CopyOnWriteArrayList<>();
            List<String> deltas = new CopyOnWriteArrayList<>();
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ModelRuntime runtime = ProviderRegistry.resolve("anthropic").build(
                    request("anthropic", baseUrl, "claude-test", Duration.ofSeconds(5), false,
                            (model, usage) -> usages.add(usage)));
            AiMessage message = runtime.stream(List.of(UserMessage.from("hi")),
                    List.of(calculatorTool()), deltas::add);

            assertEquals(List.of("Hel", "lo"), deltas);
            assertEquals("Hello", message.text());
            assertEquals(1, message.toolExecutionRequests().size());
            ToolExecutionRequest tool = message.toolExecutionRequests().get(0);
            assertEquals("toolu_9", tool.id());
            assertEquals("calculator", tool.name());
            assertEquals("3+3", MAPPER.readTree(tool.arguments()).path("expression").asText());
            assertEquals(1, usages.size());
            assertEquals(9, usages.get(0).inputTokenCount());
            assertEquals(4, usages.get(0).outputTokenCount());
            assertTrue(body.get().contains("\"stream\":true"));
            assertEquals("text/event-stream", accept.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void geminiContractSendsSystemToolsFunctionResultsAndUsage() throws Exception {
        AtomicReference<String> path = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();
        AtomicReference<String> keyHeader = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            path.set(exchange.getRequestURI().getPath());
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            keyHeader.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
            byte[] response = ("{\"candidates\":[{\"content\":{\"parts\":["
                    + "{\"text\":\"gemini answer\"},"
                    + "{\"functionCall\":{\"name\":\"calculator\",\"args\":{\"expression\":\"4*4\"}}}]}}],"
                    + "\"usageMetadata\":{\"promptTokenCount\":8,\"candidatesTokenCount\":3}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1beta";
            ModelRuntime runtime = ProviderRegistry.resolve("gemini")
                    .build(request("gemini", baseUrl, "gemini-test"));
            List<ChatMessage> messages = List.of(
                    SystemMessage.from("you are helpful"),
                    UserMessage.from("what is 4*4"),
                    AiMessage.builder().text("calculating")
                            .toolExecutionRequests(List.of(ToolExecutionRequest.builder()
                                    .id("call_prev").name("calculator")
                                    .arguments("{\"expression\":\"2+2\"}").build()))
                            .build(),
                    ToolExecutionResultMessage.from("call_prev", "calculator", "4"),
                    UserMessage.from("again"));
            ChatResponse response = runtime.chat().chat(ChatRequest.builder()
                    .messages(messages)
                    .parameters(ChatRequestParameters.builder()
                            .toolSpecifications(List.of(calculatorTool())).build())
                    .build());

            assertEquals("/v1beta/models/gemini-test:generateContent", path.get());
            assertEquals("test-key", keyHeader.get());
            JsonNode sent = MAPPER.readTree(body.get());
            assertEquals("you are helpful", sent.path("systemInstruction").path("parts")
                    .get(0).path("text").asText());
            assertEquals(4, sent.path("contents").size());
            assertEquals("user", sent.path("contents").get(0).path("role").asText());
            assertEquals("model", sent.path("contents").get(1).path("role").asText());
            assertEquals("calculating", sent.path("contents").get(1).path("parts")
                    .get(0).path("text").asText());
            assertEquals("calculator", sent.path("contents").get(1).path("parts")
                    .get(1).path("functionCall").path("name").asText());
            assertEquals("2+2", sent.path("contents").get(1).path("parts")
                    .get(1).path("functionCall").path("args").path("expression").asText());
            assertEquals("calculator", sent.path("contents").get(2).path("parts")
                    .get(0).path("functionResponse").path("name").asText());
            assertEquals("4", sent.path("contents").get(2).path("parts")
                    .get(0).path("functionResponse").path("response").path("result").asText());
            assertEquals("calculator", sent.path("tools").get(0).path("functionDeclarations")
                    .get(0).path("name").asText());

            assertEquals("gemini answer", response.aiMessage().text());
            assertEquals(1, response.aiMessage().toolExecutionRequests().size());
            ToolExecutionRequest tool = response.aiMessage().toolExecutionRequests().get(0);
            assertEquals("calculator", tool.name());
            assertEquals("4*4", MAPPER.readTree(tool.arguments()).path("expression").asText());
            assertEquals(8, response.tokenUsage().inputTokenCount());
            assertEquals(3, response.tokenUsage().outputTokenCount());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void geminiStreamingParsesSseChunksAndToolCall() throws Exception {
        AtomicReference<String> path = new AtomicReference<>();
        AtomicReference<String> query = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            path.set(exchange.getRequestURI().getPath());
            query.set(exchange.getRequestURI().getQuery());
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            writeSse(exchange,
                    "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Gem\"}]}}],\"usageMetadata\":{\"promptTokenCount\":6,\"candidatesTokenCount\":1}}",
                    "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"ini\"},{\"functionCall\":{\"name\":\"calculator\",\"args\":{\"expression\":\"4*4\"}}}]}}],\"usageMetadata\":{\"promptTokenCount\":6,\"candidatesTokenCount\":3}}");
        });
        server.start();
        try {
            List<TokenUsage> usages = new CopyOnWriteArrayList<>();
            List<String> deltas = new CopyOnWriteArrayList<>();
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1beta";
            ModelRuntime runtime = ProviderRegistry.resolve("gemini").build(
                    request("gemini", baseUrl, "gemini-test", Duration.ofSeconds(5), false,
                            (model, usage) -> usages.add(usage)));
            AiMessage message = runtime.stream(List.of(UserMessage.from("hi")),
                    List.of(calculatorTool()), deltas::add);

            assertEquals("/v1beta/models/gemini-test:streamGenerateContent", path.get());
            assertEquals("alt=sse", query.get());
            assertTrue(body.get().contains("\"contents\""));
            assertEquals(List.of("Gem", "ini"), deltas);
            assertEquals("Gemini", message.text());
            assertEquals(1, message.toolExecutionRequests().size());
            ToolExecutionRequest tool = message.toolExecutionRequests().get(0);
            assertEquals("calculator", tool.name());
            assertEquals("4*4", MAPPER.readTree(tool.arguments()).path("expression").asText());
            assertEquals(1, usages.size());
            assertEquals(6, usages.get(0).inputTokenCount());
            assertEquals(3, usages.get(0).outputTokenCount());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void providerHttpErrorsMapToLangChain4jExceptionsAndRetryClassification() throws Exception {
        for (int status : new int[]{400, 401, 403, 429, 500, 503}) {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                exchange.getRequestBody().readAllBytes();
                byte[] response = ("{\"error\":\"status-" + status + "\"}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
            server.start();
            try {
                String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
                ModelRuntime runtime = ProviderRegistry.resolve("anthropic")
                        .build(request("anthropic", baseUrl, "claude-test"));
                RuntimeException error = assertThrows(RuntimeException.class,
                        () -> runtime.invoke(List.of(UserMessage.from("hi"))));
                HttpException http = findCause(error, HttpException.class);
                assertNotNull(http, "status " + status + " -> " + error);
                assertEquals(status, http.statusCode());
                boolean expectedTransient = status == 408 || status == 429 || status >= 500;
                assertEquals(expectedTransient, LlmErrors.isTransient(error),
                        "status " + status + " transient classification");
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void streamingHttpErrorMapsToHttpException() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] response = "{\"error\":\"rate limited\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(429, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ModelRuntime runtime = ProviderRegistry.resolve("gemini")
                    .build(request("gemini", baseUrl, "gemini-test"));
            RuntimeException error = assertThrows(RuntimeException.class,
                    () -> runtime.stream(List.of(UserMessage.from("hi")), List.of(), delta -> {}));
            HttpException http = findCause(error, HttpException.class);
            assertNotNull(http, String.valueOf(error));
            assertEquals(429, http.statusCode());
            assertTrue(LlmErrors.isTransient(error));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void providerTimeoutMapsToRetriableTimeoutException() throws Exception {
        java.util.concurrent.ExecutorService executor =
                java.util.concurrent.Executors.newSingleThreadExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(executor);
        server.createContext("/", exchange -> {
            try {
                Thread.sleep(800);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            byte[] response = "{\"candidates\":[],\"usageMetadata\":{}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            try {
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } catch (Exception ignored) {
                // 客户端已超时断开。
            }
            exchange.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ModelRuntime runtime = ProviderRegistry.resolve("gemini").build(
                    request("gemini", baseUrl, "gemini-test", Duration.ofMillis(150), false,
                            ModelRuntime.noopUsageSink()));
            RuntimeException error = assertThrows(RuntimeException.class,
                    () -> runtime.invoke(List.of(UserMessage.from("hi"))));
            TimeoutException timeout = findCause(error, TimeoutException.class);
            assertNotNull(timeout, String.valueOf(error));
            assertTrue(LlmErrors.isTransient(error));
        } finally {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    @Test
    void toolSafeStreamingFallsBackToNonStreamingRequest() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/messages", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = ("{\"content\":[{\"type\":\"text\",\"text\":\"non-stream answer\"}],"
                    + "\"usage\":{\"input_tokens\":2,\"output_tokens\":3}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ModelRuntime runtime = ProviderRegistry.resolve("anthropic").build(
                    request("anthropic", baseUrl, "claude-test", Duration.ofSeconds(5), true,
                            ModelRuntime.noopUsageSink()));
            List<String> deltas = new ArrayList<>();
            AiMessage message = runtime.stream(List.of(UserMessage.from("hi")),
                    List.of(calculatorTool()), deltas::add);
            assertEquals("non-stream answer", message.text());
            assertEquals(List.of("non-stream answer"), deltas);
            assertFalse(body.get().contains("\"stream\":true"));
            assertTrue(body.get().contains("\"tools\""));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void providerBaseUrlPathsAreNormalized() {
        assertEquals("https://api.anthropic.com/v1/messages",
                ProviderHttpModels.anthropicUrl("https://api.anthropic.com"));
        assertEquals("https://api.anthropic.com/v1/messages",
                ProviderHttpModels.anthropicUrl("https://api.anthropic.com/v1"));
        assertEquals("https://proxy.example/v1/messages",
                ProviderHttpModels.anthropicUrl("https://proxy.example/v1/messages/"));
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models/gemini-test:generateContent",
                ProviderHttpModels.geminiUrl(request("gemini", "", "gemini-test"), false));
        assertEquals("http://proxy/v1beta/models/gemini-test:streamGenerateContent?alt=sse",
                ProviderHttpModels.geminiUrl(
                        request("gemini", "http://proxy/v1beta/", "gemini-test"), true));
    }

    @Test
    void settingsAcceptAnthropicAndGeminiAndBuildFallbacks() {
        assertTrue(Settings.KNOWN_PROVIDERS.containsAll(List.of("anthropic", "gemini")));
        assertTrue(ProviderRegistry.registered().containsAll(List.of("anthropic", "gemini")));

        Settings anthropic = Settings.load(Map.of(
                "ENV", "development",
                "LLM_PROVIDER", "anthropic",
                "LLM_BASE_URL", "https://api.anthropic.com",
                "LLM_API_KEY", "test-key",
                "LLM_MODEL", "claude-test",
                "LLM_FALLBACKS",
                "[{\"base_url\":\"https://fallback.example/v1/messages\",\"model\":\"claude-fallback\"}]"),
                null);
        assertEquals("anthropic", anthropic.llm.provider);
        ModelRuntime main = LlmFactory.buildLlm(anthropic, "main", ModelRuntime.noopUsageSink());
        assertNotNull(main.chat());
        assertNotNull(main.streaming());
        List<ModelRuntime> fallbacks = LlmFactory.buildFallbacks(anthropic, ModelRuntime.noopUsageSink());
        assertEquals(1, fallbacks.size());
        assertNotNull(fallbacks.get(0).chat());
        assertNotNull(fallbacks.get(0).streaming());

        Settings gemini = Settings.load(Map.of(
                "ENV", "development",
                "LLM_PROVIDER", "gemini",
                "LLM_BASE_URL", "https://generativelanguage.googleapis.com/v1beta",
                "LLM_API_KEY", "test-key",
                "LLM_MODEL", "gemini-test"), null);
        assertEquals("gemini", gemini.llm.provider);
        ModelRuntime geminiRuntime = LlmFactory.buildLlm(gemini, "main", ModelRuntime.noopUsageSink());
        assertNotNull(geminiRuntime.chat());
        assertNotNull(geminiRuntime.streaming());

        Settings.SettingsError unknown = assertThrows(Settings.SettingsError.class,
                () -> Settings.load(Map.of("ENV", "development", "LLM_PROVIDER", "claude-native"), null));
        assertTrue(unknown.getMessage().contains("unknown LLM_PROVIDER"));

        Settings.SettingsError missingBase = assertThrows(Settings.SettingsError.class,
                () -> Settings.load(Map.of(
                        "ENV", "development",
                        "LLM_PROVIDER", "anthropic",
                        "LLM_API_KEY", "test-key"), null));
        assertTrue(missingBase.getMessage().contains("LLM_BASE_URL"));
    }
}
