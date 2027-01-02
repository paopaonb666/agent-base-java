package io.github.paopaonb666.agentbase.core.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.TimeoutException;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.DefaultChatRequestParameters;
import dev.langchain4j.model.chat.request.json.JsonAnyOfSchema;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonEnumSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNumberSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonReferenceSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.TokenUsage;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** 原始 HTTP provider 适配器共用工具（Anthropic/Gemini 协议转换、请求与 SSE 流式解析）。 */
final class ProviderHttpModels {

    static final ObjectMapper MAPPER = new ObjectMapper();

    private ProviderHttpModels() {}

    static String post(String url, String body, Duration timeout, String... headers) {
        HttpResponse<String> response;
        try {
            response = HttpClient.newBuilder()
                    .connectTimeout(connectTimeout(timeout)).build()
                    .send(requestBuilder(url, body, false, timeout, headers).build(),
                            HttpResponse.BodyHandlers.ofString());
        } catch (HttpTimeoutException e) {
            throw new TimeoutException("provider request timeout: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("provider request interrupted", e);
        } catch (Exception e) {
            throw new IllegalStateException("provider request failed: " + e.getMessage(), e);
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw httpFailure(response.statusCode(), response.body());
        }
        return response.body();
    }

    /** SSE 流式 POST：逐行读取响应，回调在独立守护线程触发（调用方立即返回，idle 看门狗可生效）。 */
    static void streamPost(String url, String body, Duration timeout,
                           java.util.function.Consumer<String> onLine, String... headers) {
        HttpResponse<InputStream> response;
        try {
            response = HttpClient.newBuilder()
                    .connectTimeout(connectTimeout(timeout)).build()
                    .send(requestBuilder(url, body, true, timeout, headers).build(),
                            HttpResponse.BodyHandlers.ofInputStream());
        } catch (HttpTimeoutException e) {
            throw new TimeoutException("provider request timeout: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("provider request interrupted", e);
        } catch (Exception e) {
            throw new IllegalStateException("provider request failed: " + e.getMessage(), e);
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            String errorBody = "";
            try (InputStream in = response.body()) {
                errorBody = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            } catch (Exception ignored) {
                // 错误体读取失败不覆盖状态码。
            }
            throw httpFailure(response.statusCode(), errorBody);
        }
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                onLine.accept(line);
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException("provider stream read failed: " + e.getMessage(), e);
        }
    }

    private static Duration requestTimeout(ProviderRequest req) {
        Duration t = req == null ? null : req.timeout();
        return t == null || t.isZero() || t.isNegative() ? Duration.ofSeconds(120) : t;
    }

    private static Duration connectTimeout(Duration timeout) {
        Duration cap = Duration.ofSeconds(20);
        return timeout == null || timeout.compareTo(cap) > 0 ? cap : timeout;
    }

    private static HttpRequest.Builder requestBuilder(String url, String body, boolean stream,
                                                      Duration timeout, String... headers) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(timeout == null || timeout.isZero() || timeout.isNegative()
                        ? Duration.ofSeconds(120) : timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (stream) {
            builder.header("Accept", "text/event-stream");
        }
        for (int i = 0; i + 1 < headers.length; i += 2) {
            builder.header(headers[i], headers[i + 1]);
        }
        return builder;
    }

    private static HttpException httpFailure(int status, String body) {
        return new HttpException(status, "provider HTTP " + status + ": " + body);
    }

    static String sseData(String line) {
        if (line == null || !line.startsWith("data:")) {
            return null;
        }
        return line.substring(5).trim();
    }

    static String textOf(UserMessage message) {
        if (message == null) {
            return "";
        }
        if (message.hasSingleText()) {
            return message.singleText();
        }
        StringBuilder sb = new StringBuilder();
        message.contents().forEach(c -> {
            if (c instanceof dev.langchain4j.data.message.TextContent tc) {
                sb.append(tc.text());
            }
        });
        return sb.toString();
    }

    static JsonNode schemaNode(ToolSpecification spec) {
        if (spec == null || spec.parameters() == null) {
            return MAPPER.createObjectNode();
        }
        return schemaElementNode(spec.parameters());
    }

    private static JsonNode schemaElementNode(JsonSchemaElement element) {
        ObjectNode node = MAPPER.createObjectNode();
        if (element == null) {
            return node;
        }
        if (element instanceof JsonObjectSchema object) {
            node.put("type", "object");
            if (object.description() != null && !object.description().isBlank()) {
                node.put("description", object.description());
            }
            ObjectNode properties = node.putObject("properties");
            if (object.properties() != null) {
                for (Map.Entry<String, JsonSchemaElement> entry : object.properties().entrySet()) {
                    properties.set(entry.getKey(), schemaElementNode(entry.getValue()));
                }
            }
            if (object.required() != null && !object.required().isEmpty()) {
                ArrayNode required = node.putArray("required");
                object.required().forEach(required::add);
            }
            if (object.additionalProperties() != null) {
                node.put("additionalProperties", object.additionalProperties());
            }
            if (object.definitions() != null && !object.definitions().isEmpty()) {
                ObjectNode definitions = node.putObject("definitions");
                for (Map.Entry<String, JsonSchemaElement> entry : object.definitions().entrySet()) {
                    definitions.set(entry.getKey(), schemaElementNode(entry.getValue()));
                }
            }
            return node;
        }
        if (element instanceof JsonStringSchema string) {
            node.put("type", "string");
            if (string.description() != null && !string.description().isBlank()) {
                node.put("description", string.description());
            }
            return node;
        }
        if (element instanceof JsonIntegerSchema integer) {
            node.put("type", "integer");
            if (integer.description() != null && !integer.description().isBlank()) {
                node.put("description", integer.description());
            }
            return node;
        }
        if (element instanceof JsonNumberSchema number) {
            node.put("type", "number");
            if (number.description() != null && !number.description().isBlank()) {
                node.put("description", number.description());
            }
            return node;
        }
        if (element instanceof JsonBooleanSchema bool) {
            node.put("type", "boolean");
            if (bool.description() != null && !bool.description().isBlank()) {
                node.put("description", bool.description());
            }
            return node;
        }
        if (element instanceof JsonArraySchema array) {
            node.put("type", "array");
            if (array.description() != null && !array.description().isBlank()) {
                node.put("description", array.description());
            }
            if (array.items() != null) {
                node.set("items", schemaElementNode(array.items()));
            }
            return node;
        }
        if (element instanceof JsonEnumSchema enumSchema) {
            node.put("type", "string");
            if (enumSchema.description() != null && !enumSchema.description().isBlank()) {
                node.put("description", enumSchema.description());
            }
            ArrayNode values = node.putArray("enum");
            if (enumSchema.enumValues() != null) {
                enumSchema.enumValues().forEach(values::add);
            }
            return node;
        }
        if (element instanceof JsonAnyOfSchema anyOf) {
            if (anyOf.description() != null && !anyOf.description().isBlank()) {
                node.put("description", anyOf.description());
            }
            ArrayNode alternatives = node.putArray("anyOf");
            if (anyOf.anyOf() != null) {
                for (JsonSchemaElement alternative : anyOf.anyOf()) {
                    alternatives.add(schemaElementNode(alternative));
                }
            }
            return node;
        }
        if (element instanceof JsonReferenceSchema reference) {
            node.put("$ref", reference.reference() == null ? "" : reference.reference());
            if (reference.description() != null && !reference.description().isBlank()) {
                node.put("description", reference.description());
            }
            return node;
        }
        return node;
    }

    static JsonNode parseArgs(String args) {
        try {
            return args == null || args.isBlank() ? MAPPER.createObjectNode() : MAPPER.readTree(args);
        } catch (Exception e) {
            return MAPPER.createObjectNode();
        }
    }

    // ── Anthropic Messages API ──────────────────────────────────────────

    static String anthropicUrl(String base) {
        String b = base == null || base.isBlank() ? "https://api.anthropic.com" : base.replaceAll("/+$", "");
        if (b.endsWith("/messages")) return b;
        if (b.endsWith("/v1")) return b + "/messages";
        return b + "/v1/messages";
    }

    static ObjectNode anthropicBody(ProviderRequest req, ChatRequest request) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("model", req.model());
        body.put("max_tokens", 4096);
        ArrayNode messages = body.putArray("messages");
        StringBuilder system = new StringBuilder();
        for (ChatMessage msg : request.messages()) {
            if (msg instanceof SystemMessage sm) {
                if (!system.isEmpty()) system.append("\n");
                system.append(sm.text());
            } else if (msg instanceof UserMessage um) {
                ObjectNode m = messages.addObject();
                m.put("role", "user");
                m.put("content", textOf(um));
            } else if (msg instanceof AiMessage am) {
                ObjectNode m = messages.addObject();
                m.put("role", "assistant");
                ArrayNode content = m.putArray("content");
                if (am.text() != null && !am.text().isEmpty()) {
                    content.addObject().put("type", "text").put("text", am.text());
                }
                if (am.toolExecutionRequests() != null) {
                    for (ToolExecutionRequest tr : am.toolExecutionRequests()) {
                        ObjectNode block = content.addObject();
                        block.put("type", "tool_use");
                        block.put("id", tr.id() == null ? "call_" + System.nanoTime() : tr.id());
                        block.put("name", tr.name());
                        block.set("input", parseArgs(tr.arguments()));
                    }
                }
            } else if (msg instanceof ToolExecutionResultMessage trm) {
                ObjectNode m = messages.addObject();
                m.put("role", "user");
                ArrayNode content = m.putArray("content");
                ObjectNode block = content.addObject();
                block.put("type", "tool_result");
                block.put("tool_use_id", trm.id() == null ? "" : trm.id());
                block.put("content", trm.text() == null ? "" : trm.text());
            }
        }
        if (!system.isEmpty()) {
            body.put("system", system.toString());
        }
        if (request.toolSpecifications() != null && !request.toolSpecifications().isEmpty()) {
            ArrayNode tools = body.putArray("tools");
            for (ToolSpecification spec : request.toolSpecifications()) {
                ObjectNode t = tools.addObject();
                t.put("name", spec.name());
                t.put("description", spec.description() == null ? "" : spec.description());
                t.set("input_schema", schemaNode(spec));
            }
        }
        return body;
    }

    private static ChatResponse parseAnthropic(String raw) {
        try {
            JsonNode root = MAPPER.readTree(raw);
            StringBuilder text = new StringBuilder();
            List<ToolExecutionRequest> toolReqs = new ArrayList<>();
            for (JsonNode block : root.path("content")) {
                String type = block.path("type").asText();
                if ("text".equals(type)) {
                    text.append(block.path("text").asText(""));
                } else if ("tool_use".equals(type)) {
                    toolReqs.add(ToolExecutionRequest.builder()
                            .id(block.path("id").asText())
                            .name(block.path("name").asText())
                            .arguments(block.path("input").toString())
                            .build());
                }
            }
            JsonNode usage = root.path("usage");
            return chatResponse(text.toString(), toolReqs,
                    usage.path("input_tokens").asInt(0),
                    usage.path("output_tokens").asInt(0));
        } catch (Exception e) {
            throw new IllegalStateException("anthropic response parse failed", e);
        }
    }

    private static ChatResponse chatResponse(String text, List<ToolExecutionRequest> toolReqs,
                                             int inputTokens, int outputTokens) {
        AiMessage.Builder ai = AiMessage.builder().text(text == null || text.isEmpty() ? null : text);
        if (toolReqs != null && !toolReqs.isEmpty()) {
            ai.toolExecutionRequests(toolReqs);
        }
        return ChatResponse.builder().aiMessage(ai.build())
                .tokenUsage(new TokenUsage(inputTokens, outputTokens)).build();
    }

    static final class ToolAcc {
        final String id;
        final String name;
        final StringBuilder args = new StringBuilder();

        ToolAcc(String id, String name) {
            this.id = id == null || id.isBlank() ? "call_" + System.nanoTime() : id;
            this.name = name == null ? "" : name;
        }
    }

    static final class AnthropicChatModel implements ChatModel {
        private final ProviderRequest req;

        AnthropicChatModel(ProviderRequest req) {
            this.req = req;
        }

        @Override
        public ChatResponse doChat(ChatRequest request) {
            String response = post(anthropicUrl(req.baseUrl()),
                    anthropicBody(req, request).toString(), requestTimeout(req),
                    "x-api-key", req.apiKey(), "anthropic-version", "2023-06-01");
            return parseAnthropic(response);
        }

        @Override public ChatRequestParameters defaultRequestParameters() { return DefaultChatRequestParameters.EMPTY; }
        @Override public List<ChatModelListener> listeners() { return List.of(); }
        @Override public ModelProvider provider() { return ModelProvider.OTHER; }
        @Override public Set<Capability> supportedCapabilities() { return Set.of(); }
    }

    /** Anthropic Messages 原生 SSE 流式实现：text_delta 逐块回调，tool_use 按 index 聚合参数。 */
    static final class AnthropicStreamingChatModel implements StreamingChatModel {
        private final ProviderRequest req;

        AnthropicStreamingChatModel(ProviderRequest req) {
            this.req = req;
        }

        @Override
        public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
            Thread worker = new Thread(() -> runStream(request, handler),
                    "anthropic-stream-" + req.model());
            worker.setDaemon(true);
            worker.start();
        }

        private void runStream(ChatRequest request, StreamingChatResponseHandler handler) {
            try {
                ObjectNode body = anthropicBody(req, request);
                body.put("stream", true);
                StringBuilder text = new StringBuilder();
                Map<Integer, ToolAcc> tools = new TreeMap<>();
                int[] inputTokens = {0};
                int[] outputTokens = {0};
                streamPost(anthropicUrl(req.baseUrl()), body.toString(), requestTimeout(req), line -> {
                    String data = sseData(line);
                    if (data == null || data.isEmpty()) {
                        return;
                    }
                    JsonNode event;
                    try {
                        event = MAPPER.readTree(data);
                    } catch (Exception ignored) {
                        return;
                    }
                    switch (event.path("type").asText("")) {
                        case "error" -> throw new IllegalStateException("anthropic stream error: "
                                + event.path("error").path("message").asText(data));
                        case "message_start" -> inputTokens[0] = event.path("message")
                                .path("usage").path("input_tokens").asInt(0);
                        case "content_block_start" -> {
                            JsonNode block = event.path("content_block");
                            if ("tool_use".equals(block.path("type").asText())) {
                                tools.put(event.path("index").asInt(tools.size()),
                                        new ToolAcc(block.path("id").asText(),
                                                block.path("name").asText()));
                            }
                        }
                        case "content_block_delta" -> {
                            JsonNode delta = event.path("delta");
                            String deltaType = delta.path("type").asText("");
                            if ("text_delta".equals(deltaType)) {
                                String chunk = delta.path("text").asText("");
                                if (!chunk.isEmpty()) {
                                    text.append(chunk);
                                    handler.onPartialResponse(chunk);
                                }
                            } else if ("input_json_delta".equals(deltaType)) {
                                ToolAcc acc = tools.get(event.path("index").asInt(-1));
                                if (acc != null) {
                                    acc.args.append(delta.path("partial_json").asText(""));
                                }
                            }
                        }
                        case "message_delta" -> {
                            JsonNode usage = event.path("usage");
                            if (usage.has("output_tokens")) {
                                outputTokens[0] = usage.path("output_tokens").asInt(outputTokens[0]);
                            }
                        }
                        default -> { }
                    }
                }, "x-api-key", req.apiKey(), "anthropic-version", "2023-06-01");
                List<ToolExecutionRequest> toolReqs = new ArrayList<>();
                for (ToolAcc acc : tools.values()) {
                    String args = acc.args.toString().isBlank() ? "{}" : acc.args.toString();
                    toolReqs.add(ToolExecutionRequest.builder()
                            .id(acc.id).name(acc.name).arguments(args).build());
                }
                handler.onCompleteResponse(chatResponse(text.toString(), toolReqs,
                        inputTokens[0], outputTokens[0]));
            } catch (Throwable e) {
                handler.onError(e);
            }
        }

        @Override public ChatRequestParameters defaultRequestParameters() { return DefaultChatRequestParameters.EMPTY; }
        @Override public List<ChatModelListener> listeners() { return List.of(); }
        @Override public ModelProvider provider() { return ModelProvider.OTHER; }
        @Override public Set<Capability> supportedCapabilities() { return Set.of(); }
    }

    // ── Google Gemini generateContent API ───────────────────────────────

    static String geminiBase(ProviderRequest req) {
        return req.baseUrl() == null || req.baseUrl().isBlank()
                ? "https://generativelanguage.googleapis.com/v1beta"
                : req.baseUrl().replaceAll("/+$", "");
    }

    static String geminiUrl(ProviderRequest req, boolean stream) {
        return geminiBase(req) + "/models/" + req.model()
                + (stream ? ":streamGenerateContent?alt=sse" : ":generateContent");
    }

    static ObjectNode geminiBody(ProviderRequest req, ChatRequest request) {
        ObjectNode body = MAPPER.createObjectNode();
        ArrayNode contents = body.putArray("contents");
        StringBuilder system = new StringBuilder();
        for (ChatMessage msg : request.messages()) {
            if (msg instanceof SystemMessage sm) {
                if (!system.isEmpty()) system.append("\n");
                system.append(sm.text());
            } else if (msg instanceof UserMessage um) {
                ObjectNode m = contents.addObject();
                m.put("role", "user");
                m.putArray("parts").addObject().put("text", textOf(um));
            } else if (msg instanceof AiMessage am) {
                ObjectNode m = contents.addObject();
                m.put("role", "model");
                ArrayNode parts = m.putArray("parts");
                if (am.text() != null && !am.text().isEmpty()) {
                    parts.addObject().put("text", am.text());
                }
                if (am.toolExecutionRequests() != null) {
                    for (ToolExecutionRequest tr : am.toolExecutionRequests()) {
                        ObjectNode p = parts.addObject();
                        ObjectNode fc = p.putObject("functionCall");
                        fc.put("name", tr.name());
                        fc.set("args", parseArgs(tr.arguments()));
                    }
                }
            } else if (msg instanceof ToolExecutionResultMessage trm) {
                ObjectNode m = contents.addObject();
                m.put("role", "user");
                ObjectNode p = m.putArray("parts").addObject();
                ObjectNode fr = p.putObject("functionResponse");
                fr.put("name", trm.toolName());
                fr.putObject("response").put("result", trm.text() == null ? "" : trm.text());
            }
        }
        if (!system.isEmpty()) {
            body.putObject("systemInstruction").putArray("parts").addObject().put("text", system.toString());
        }
        if (request.toolSpecifications() != null && !request.toolSpecifications().isEmpty()) {
            ArrayNode decls = body.putArray("tools").addObject().putArray("functionDeclarations");
            for (ToolSpecification spec : request.toolSpecifications()) {
                ObjectNode d = decls.addObject();
                d.put("name", spec.name());
                d.put("description", spec.description() == null ? "" : spec.description());
                d.set("parameters", schemaNode(spec));
            }
        }
        return body;
    }

    private static ChatResponse parseGemini(String raw) {
        try {
            JsonNode root = MAPPER.readTree(raw);
            JsonNode parts = root.path("candidates").path(0).path("content").path("parts");
            StringBuilder text = new StringBuilder();
            List<ToolExecutionRequest> toolReqs = new ArrayList<>();
            for (JsonNode part : parts) {
                if (part.has("text")) {
                    text.append(part.path("text").asText(""));
                } else if (part.has("functionCall")) {
                    JsonNode fc = part.path("functionCall");
                    toolReqs.add(ToolExecutionRequest.builder()
                            .id("call_" + System.nanoTime())
                            .name(fc.path("name").asText())
                            .arguments(fc.path("args").toString())
                            .build());
                }
            }
            JsonNode usage = root.path("usageMetadata");
            return chatResponse(text.toString(), toolReqs,
                    usage.path("promptTokenCount").asInt(0),
                    usage.path("candidatesTokenCount").asInt(0));
        } catch (Exception e) {
            throw new IllegalStateException("gemini response parse failed", e);
        }
    }

    static final class GeminiChatModel implements ChatModel {
        private final ProviderRequest req;

        GeminiChatModel(ProviderRequest req) {
            this.req = req;
        }

        @Override
        public ChatResponse doChat(ChatRequest request) {
            String response = post(geminiUrl(req, false), geminiBody(req, request).toString(),
                    requestTimeout(req), "x-goog-api-key", req.apiKey());
            return parseGemini(response);
        }

        @Override public ChatRequestParameters defaultRequestParameters() { return DefaultChatRequestParameters.EMPTY; }
        @Override public List<ChatModelListener> listeners() { return List.of(); }
        @Override public ModelProvider provider() { return ModelProvider.OTHER; }
        @Override public Set<Capability> supportedCapabilities() { return Set.of(); }
    }

    /** Gemini streamGenerateContent 原生 SSE 流式实现：parts.text 逐块回调，functionCall 聚合。 */
    static final class GeminiStreamingChatModel implements StreamingChatModel {
        private final ProviderRequest req;

        GeminiStreamingChatModel(ProviderRequest req) {
            this.req = req;
        }

        @Override
        public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
            Thread worker = new Thread(() -> runStream(request, handler),
                    "gemini-stream-" + req.model());
            worker.setDaemon(true);
            worker.start();
        }

        private void runStream(ChatRequest request, StreamingChatResponseHandler handler) {
            try {
                StringBuilder text = new StringBuilder();
                List<ToolExecutionRequest> toolReqs = new ArrayList<>();
                int[] promptTokens = {0};
                int[] candidateTokens = {0};
                streamPost(geminiUrl(req, true), geminiBody(req, request).toString(), requestTimeout(req), line -> {
                    String data = sseData(line);
                    if (data == null || data.isEmpty()) {
                        return;
                    }
                    JsonNode chunk;
                    try {
                        chunk = MAPPER.readTree(data);
                    } catch (Exception ignored) {
                        return;
                    }
                    if (chunk.has("error")) {
                        throw new IllegalStateException("gemini stream error: "
                                + chunk.path("error").path("message").asText(data));
                    }
                    JsonNode parts = chunk.path("candidates").path(0).path("content").path("parts");
                    for (JsonNode part : parts) {
                        if (part.has("text")) {
                            String piece = part.path("text").asText("");
                            if (!piece.isEmpty()) {
                                text.append(piece);
                                handler.onPartialResponse(piece);
                            }
                        } else if (part.has("functionCall")) {
                            JsonNode fc = part.path("functionCall");
                            toolReqs.add(ToolExecutionRequest.builder()
                                    .id("call_" + System.nanoTime())
                                    .name(fc.path("name").asText())
                                    .arguments(fc.path("args").toString()).build());
                        }
                    }
                    JsonNode usage = chunk.path("usageMetadata");
                    if (usage.has("promptTokenCount")) {
                        promptTokens[0] = usage.path("promptTokenCount").asInt(0);
                    }
                    if (usage.has("candidatesTokenCount")) {
                        candidateTokens[0] = usage.path("candidatesTokenCount").asInt(0);
                    }
                }, "x-goog-api-key", req.apiKey());
                handler.onCompleteResponse(chatResponse(text.toString(), toolReqs,
                        promptTokens[0], candidateTokens[0]));
            } catch (Throwable e) {
                handler.onError(e);
            }
        }

        @Override public ChatRequestParameters defaultRequestParameters() { return DefaultChatRequestParameters.EMPTY; }
        @Override public List<ChatModelListener> listeners() { return List.of(); }
        @Override public ModelProvider provider() { return ModelProvider.OTHER; }
        @Override public Set<Capability> supportedCapabilities() { return Set.of(); }
    }
}
