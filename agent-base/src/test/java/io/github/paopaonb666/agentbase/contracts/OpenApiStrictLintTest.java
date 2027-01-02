package io.github.paopaonb666.agentbase.contracts;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * W4 契约递归 lint（v3 §8.2）：核心资源（Run/RunList/RunEvent/Usage 等显式
 * 清单）在任意嵌套深度都必须列全 {@code required} 且
 * {@code additionalProperties: false}；禁止用 {@code oneOf/anyOf/allOf}
 * 包裹核心资源绕过；/v1/runs* 与 /v1/usage 的 2xx JSON 响应与请求体必须
 * 引用核心严格 schema。
 */
class OpenApiStrictLintTest {

    private static final Set<String> CORE_SCHEMAS = new LinkedHashSet<>(List.of(
            "RunCreateRequest", "RunCreateResponse", "Run", "RunList", "RunEvent",
            "RunCancelResponse", "SteerRequest", "RunSteerResponse", "RunResumeResponse",
            "Usage", "RunUsage", "UsageDaily", "UsageList",
            "AuditEvent", "ApprovalRequest", "RunToolCalls", "RunApprovals",
            "ApprovalDecisionRequest", "ApprovalDecisionResponse", "RunReplay",
            "RunDiagnostics", "ReplayForkRequest", "ReplayForkResponse"));

    @Test
    void coreSchemasAreStrictAtAnyDepthAndNoCombinators() throws Exception {
        Map<String, Object> doc = loadDoc();
        Map<String, Object> components = map(doc.get("components"), "components");
        Map<String, Object> schemas = map(components.get("schemas"), "components.schemas");
        List<String> errors = new ArrayList<>();
        for (String name : CORE_SCHEMAS) {
            assertNotNull(schemas.get(name), () -> "缺少核心 schema：" + name);
            lintSchema(doc, schemas.get(name), "#/components/schemas/" + name, errors,
                    new LinkedHashSet<>());
        }
        assertTrue(errors.isEmpty(), () -> "OpenAPI 核心资源严格 schema lint 失败：\n"
                + String.join("\n", errors));
    }

    @Test
    void runsAndUsageOperationsUseStrictCoreSchemas() throws Exception {
        Map<String, Object> doc = loadDoc();
        Map<String, Object> paths = map(doc.get("paths"), "paths");
        List<String> errors = new ArrayList<>();
        int checkedOps = 0;
        for (Map.Entry<String, Object> pe : paths.entrySet()) {
            String path = pe.getKey();
            if (!(path.startsWith("/v1/runs") || path.equals("/v1/usage"))) {
                continue;
            }
            Map<String, Object> methods = map(pe.getValue(), path);
            for (Map.Entry<String, Object> me : methods.entrySet()) {
                String method = me.getKey().toLowerCase(java.util.Locale.ROOT);
                if (!Set.of("get", "post", "put", "patch", "delete").contains(method)) {
                    continue;
                }
                checkedOps++;
                Map<String, Object> op = map(me.getValue(), method + " " + path);
                Object requestBody = op.get("requestBody");
                if (requestBody instanceof Map<?, ?> rb) {
                    checkRef(doc, requestBodySchema(map(rb.get("content"), "requestBody.content")),
                            method + " " + path + " requestBody", errors);
                }
                Map<String, Object> responses = map(op.get("responses"), "responses");
                for (Map.Entry<String, Object> re : responses.entrySet()) {
                    String code = re.getKey();
                    if (!code.startsWith("2")) {
                        continue;
                    }
                    Map<String, Object> resp = map(re.getValue(), "response " + code);
                    Map<String, Object> content = map(resp.get("content"), "response.content");
                    if (content.containsKey("text/event-stream")) {
                        Map<String, Object> sse = map(map(content.get("text/event-stream"),
                                "sse content").get("schema"), "sse schema");
                        if (!"string".equals(sse.get("type"))) {
                            errors.add(method + " " + path + " SSE 响应 schema 必须是 string");
                        }
                        continue;
                    }
                    checkRef(doc, requestBodySchema(content), method + " " + path + " " + code, errors);
                }
            }
        }
        assertTrue(checkedOps >= 10, "应覆盖 /v1/runs* 与 /v1/usage 至少 10 个 operation，实际 " + checkedOps);
        assertTrue(errors.isEmpty(), () -> "runs/usage operation schema 引用不严格：\n"
                + String.join("\n", errors));
    }

    private static Map<String, Object> requestBodySchema(Map<String, Object> content) {
        Object json = content.get("application/json");
        if (!(json instanceof Map<?, ?> m)) {
            return Map.of();
        }
        return map(m.get("schema"), "application/json schema");
    }

    private static void checkRef(Map<String, Object> doc, Map<String, Object> schema, String where,
                                 List<String> errors) {
        Object ref = schema.get("$ref");
        if (!(ref instanceof String r) || !r.startsWith("#/components/schemas/")) {
            errors.add(where + " 2xx/请求体 schema 必须 $ref 核心严格 schema（实际：" + schema + "）");
            return;
        }
        String name = r.substring("#/components/schemas/".length());
        if (!CORE_SCHEMAS.contains(name)) {
            errors.add(where + " 引用了非核心 schema：" + name);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value, String where) {
        if (!(value instanceof Map<?, ?> m)) {
            throw new AssertionError("OpenAPI 结构缺失或类型错误：" + where);
        }
        return (Map<String, Object>) m;
    }

    private static void lintSchema(Map<String, Object> doc, Object node, String path,
                                   List<String> errors, Set<String> visiting) {
        if (node == null) {
            errors.add(path + " schema 为空");
            return;
        }
        if (node instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                lintSchema(doc, list.get(i), path + "[" + i + "]", errors, visiting);
            }
            return;
        }
        if (!(node instanceof Map<?, ?> raw)) {
            return;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> schema = (Map<String, Object>) raw;
        if (schema.containsKey("oneOf") || schema.containsKey("anyOf")
                || schema.containsKey("allOf") || schema.containsKey("not")) {
            errors.add(path + " 禁止使用 oneOf/anyOf/allOf/not 包裹核心资源");
        }
        Object ref = schema.get("$ref");
        if (ref instanceof String r) {
            if (!r.startsWith("#/components/schemas/")) {
                errors.add(path + " 不支持的 $ref：" + r);
                return;
            }
            String name = r.substring("#/components/schemas/".length());
            if (!visiting.add(name)) {
                return;
            }
            Map<String, Object> schemas = map(map(doc.get("components"), "components")
                    .get("schemas"), "components.schemas");
            Object target = schemas.get(name);
            if (target == null) {
                errors.add(path + " $ref 无法解析：" + r);
            } else {
                lintSchema(doc, target, "#/components/schemas/" + name, errors, visiting);
            }
            visiting.remove(name);
            return;
        }
        Object propsRaw = schema.get("properties");
        boolean isObject = "object".equals(schema.get("type")) || propsRaw != null;
        if (isObject) {
            if (!Boolean.FALSE.equals(schema.get("additionalProperties"))) {
                errors.add(path + " 对象 schema 必须 additionalProperties: false");
            }
            if (!(propsRaw instanceof Map<?, ?> props) || props.isEmpty()) {
                errors.add(path + " 对象 schema 必须声明非空 properties");
                return;
            }
            Object requiredRaw = schema.get("required");
            if (!(requiredRaw instanceof List<?> required)) {
                errors.add(path + " 对象 schema 必须声明 required");
            } else {
                Set<String> requiredSet = new LinkedHashSet<>();
                for (Object o : required) {
                    requiredSet.add(String.valueOf(o));
                }
                for (Object key : props.keySet()) {
                    if (!requiredSet.contains(String.valueOf(key))) {
                        errors.add(path + " required 缺少属性：" + key);
                    }
                }
                for (String key : requiredSet) {
                    if (!props.containsKey(key)) {
                        errors.add(path + " required 含未知属性：" + key);
                    }
                }
            }
            for (Map.Entry<?, ?> pe : props.entrySet()) {
                lintSchema(doc, pe.getValue(), path + ".properties." + pe.getKey(), errors, visiting);
            }
        }
        if (schema.containsKey("items")) {
            lintSchema(doc, schema.get("items"), path + ".items", errors, visiting);
        }
        assertFalse(errors.contains(path + " schema 为空"), path);
    }

    private static Map<String, Object> loadDoc() throws Exception {
        Path root = ContractsOpenApiCoverageTest.repoRoot();
        String yaml = Files.readString(root.resolve("contracts/openapi.yaml"), StandardCharsets.UTF_8);
        return map(new Yaml().load(yaml), "openapi.yaml");
    }
}
