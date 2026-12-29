package io.github.paopaonb666.agentbase.contracts;

import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends;
import io.github.paopaonb666.agentbase.entrypoints.server.routes.AgentsRoutes;
import io.github.paopaonb666.agentbase.entrypoints.server.routes.FilesRoutes;
import io.github.paopaonb666.agentbase.entrypoints.server.routes.RunsRoutes;
import io.github.paopaonb666.agentbase.entrypoints.server.routes.SystemRoutes;
import io.github.paopaonb666.agentbase.entrypoints.server.routes.TreeRoutes;
import io.github.paopaonb666.agentbase.entrypoints.server.routes.TriggersRoutes;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotatedBeanDefinitionReader;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockServletContext;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.context.support.GenericWebApplicationContext;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 契约门禁（W0）：{@code contracts/openapi.yaml} 与基座 HTTP 路由的双向覆盖。
 *
 * <p>统计规则：只统计 {@code io.github.paopaonb666.agentbase} 包下
 * {@code @RestController/@Controller} 的 handler（本测试注册
 * {@link AgentsRoutes}、{@link FilesRoutes}、{@link SystemRoutes}、
 * {@link TreeRoutes}、{@link TriggersRoutes}、{@link RunsRoutes} 六个基座控制器）；排除
 * {@code GlobalExceptionHandler}（{@code @RestControllerAdvice}）与 Spring 内部
 * 错误页/handler。完整双向覆盖（含 {@code agent-base-memory} 的
 * {@code /v1/memory*} 全部 13 个端点）由 memory 模块的
 * {@code MemoryContractsOpenApiCoverageTest} 负责；本测试校验 yaml 中
 * memory 路径存在，并对非 memory 路径做双向相等断言。
 *
 * <p>比较键 = {@code (HTTP method, path pattern, normalized produces)}：
 * produces 取注解显式值；未声明时按返回类型推断（{@code SseEmitter} →
 * {@code text/event-stream}，{@code ResponseEntity<byte[]>} →
 * {@code application/octet-stream}，其余 {@code application/json}）。
 * 同时逐 operation 校验 path/query 参数名集合与 operationId/tags 非空。
 */
class ContractsOpenApiCoverageTest {

    private record Op(String method, String path, String produces,
                      Set<String> pathParams, Set<String> queryParams,
                      String operationId, List<String> tags) {
        String key() {
            return method + " " + path + " " + produces;
        }
    }

    @Configuration
    @EnableWebMvc
    static class MvcConfig {}

    @Test
    void openApiMatchesBaseControllersBidirectionally() throws Exception {
        Path root = repoRoot();
        Map<String, Op> contract = loadContract(root.resolve("contracts/openapi.yaml"));
        Map<String, Op> actual = springHandlerMappings();

        long memoryOps = contract.values().stream()
                .filter(op -> op.path().startsWith("/v1/memory")).count();
        assertEquals(13, memoryOps,
                "openapi.yaml 必须登记 agent-base-memory 的 13 个端点（由 memory 模块测试做双向覆盖）");

        Map<String, Op> contractBase = contract.values().stream()
                .filter(op -> !op.path().startsWith("/v1/memory"))
                .collect(Collectors.toMap(Op::key, op -> op, (a, b) -> a, LinkedHashMap::new));
        assertBidirectional("基座控制器", contractBase, actual);

        for (Op op : contract.values()) {
            assertNotNull(op.operationId(), () -> "缺少 operationId：" + op.key());
            assertTrue(!op.operationId().isBlank(), () -> "operationId 为空：" + op.key());
            assertTrue(op.tags() != null && !op.tags().isEmpty(), () -> "缺少 tags：" + op.key());
        }
    }

    private static void assertBidirectional(String scope, Map<String, Op> contract, Map<String, Op> actual) {
        Set<String> contractKeys = new TreeSet<>(contract.keySet());
        Set<String> actualKeys = new TreeSet<>(actual.keySet());
        Set<String> missingInContract = new TreeSet<>(actualKeys);
        missingInContract.removeAll(contractKeys);
        Set<String> extraInContract = new TreeSet<>(contractKeys);
        extraInContract.removeAll(actualKeys);
        assertTrue(missingInContract.isEmpty(),
                () -> scope + " 路由未登记到 contracts/openapi.yaml：" + missingInContract);
        assertTrue(extraInContract.isEmpty(),
                () -> "contracts/openapi.yaml 多出代码不存在的路由：" + extraInContract);
        assertEquals(contractKeys, actualKeys, scope + " 路由集合不一致");
        for (String key : contractKeys) {
            Op c = contract.get(key);
            Op a = actual.get(key);
            assertEquals(a.pathParams(), c.pathParams(), () -> key + " path 参数集合不一致");
            assertEquals(a.queryParams(), c.queryParams(), () -> key + " query 参数集合不一致");
        }
    }

    private static Map<String, Op> springHandlerMappings() {
        Settings settings = Settings.load(Map.of("ENV", "development"), null);
        AgentRuntime runtime = mock(AgentRuntime.class);
        when(runtime.settings()).thenReturn(settings);
        AuthBackends.AuthBackend auth = (userId, sig, ts, nonce, st) ->
                userId == null || userId.isEmpty() ? "default" : userId;

        GenericWebApplicationContext ctx = new GenericWebApplicationContext();
        ctx.setServletContext(new MockServletContext());
        new AnnotatedBeanDefinitionReader(ctx).register(MvcConfig.class);
        ctx.registerBean("agentsRoutes", AgentsRoutes.class, () -> new AgentsRoutes(runtime, auth));
        ctx.registerBean("filesRoutes", FilesRoutes.class, () -> new FilesRoutes(runtime, auth));
        ctx.registerBean("systemRoutes", SystemRoutes.class, () -> new SystemRoutes(runtime, auth, null));
        ctx.registerBean("treeRoutes", TreeRoutes.class, () -> new TreeRoutes(runtime, auth));
        ctx.registerBean("triggersRoutes", TriggersRoutes.class, () -> new TriggersRoutes(runtime, auth, null));
        ctx.registerBean("runsRoutes", RunsRoutes.class, () -> new RunsRoutes(runtime, auth));
        ctx.refresh();
        try {
            RequestMappingHandlerMapping mapping = ctx.getBean(RequestMappingHandlerMapping.class);
            Map<String, Op> out = new LinkedHashMap<>();
            for (Map.Entry<RequestMappingInfo, HandlerMethod> e : mapping.getHandlerMethods().entrySet()) {
                RequestMappingInfo info = e.getKey();
                HandlerMethod hm = e.getValue();
                Class<?> beanType = hm.getBeanType();
                if (!beanType.getName().startsWith("io.github.paopaonb666.agentbase.")) {
                    continue;
                }
                Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
                assertTrue(!methods.isEmpty(), () -> "路由缺少 HTTP method：" + info);
                Set<String> produces = info.getProducesCondition().getProducibleMediaTypes().stream()
                        .map(mt -> normalize(mt.toString()))
                        .collect(Collectors.toCollection(LinkedHashSet::new));
                if (produces.isEmpty()) {
                    produces.add(inferProduces(hm));
                }
                Set<String> pathParams = new TreeSet<>();
                Set<String> queryParams = new TreeSet<>();
                for (var mp : hm.getMethodParameters()) {
                    PathVariable pv = mp.getParameterAnnotation(PathVariable.class);
                    if (pv != null) {
                        pathParams.add(annotationName(pv.value(), pv.name(), mp.getParameterName()));
                    }
                    RequestParam rp = mp.getParameterAnnotation(RequestParam.class);
                    if (rp != null && !MultipartFile.class.isAssignableFrom(mp.getParameterType())) {
                        queryParams.add(annotationName(rp.value(), rp.name(), mp.getParameterName()));
                    }
                }
                for (String pattern : info.getPatternValues()) {
                    for (RequestMethod rm : methods) {
                        Op op = new Op(rm.name(), pattern, String.join(",", produces),
                                pathParams, queryParams, "", List.of());
                        out.put(op.key(), op);
                    }
                }
            }
            return out;
        } finally {
            ctx.close();
        }
    }

    private static String annotationName(String value, String name, String paramName) {
        if (value != null && !value.isEmpty()) {
            return value;
        }
        if (name != null && !name.isEmpty()) {
            return name;
        }
        return paramName;
    }

    private static String inferProduces(HandlerMethod hm) {
        Class<?> rt = hm.getReturnType().getParameterType();
        if (rt.getName().equals("org.springframework.web.servlet.mvc.method.annotation.SseEmitter")) {
            return "text/event-stream";
        }
        if (rt.getName().equals("org.springframework.http.ResponseEntity")
                && hm.getMethod().getGenericReturnType().getTypeName().contains("byte[]")) {
            return "application/octet-stream";
        }
        return "application/json";
    }

    private static String normalize(String mediaType) {
        return mediaType.toLowerCase(Locale.ROOT).replace(" ", "");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Op> loadContract(Path yamlPath) throws IOException {
        Map<String, Object> doc = new Yaml().load(Files.readString(yamlPath, StandardCharsets.UTF_8));
        Map<String, Object> paths = (Map<String, Object>) doc.get("paths");
        assertNotNull(paths, "openapi.yaml 缺少 paths");
        Map<String, Op> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> pe : paths.entrySet()) {
            String path = pe.getKey();
            Map<String, Object> methods = (Map<String, Object>) pe.getValue();
            for (Map.Entry<String, Object> me : methods.entrySet()) {
                String method = me.getKey().toUpperCase(Locale.ROOT);
                if (!Set.of("GET", "POST", "PUT", "PATCH", "DELETE").contains(method)) {
                    continue;
                }
                Map<String, Object> op = (Map<String, Object>) me.getValue();
                Object producesRaw = op.get("x-produces");
                assertNotNull(producesRaw, () -> "缺少 x-produces：" + method + " " + path);
                String produces = ((List<Object>) producesRaw).stream()
                        .map(String::valueOf).map(ContractsOpenApiCoverageTest::normalize)
                        .collect(Collectors.joining(","));
                Set<String> pathParams = new TreeSet<>();
                Set<String> queryParams = new TreeSet<>();
                Object paramsRaw = op.get("parameters");
                if (paramsRaw instanceof List<?> list) {
                    for (Object p : list) {
                        Map<String, Object> pm = (Map<String, Object>) p;
                        String name = String.valueOf(pm.get("name"));
                        String in = String.valueOf(pm.get("in"));
                        if ("path".equals(in)) {
                            pathParams.add(name);
                        } else if ("query".equals(in)) {
                            queryParams.add(name);
                        }
                    }
                }
                Set<String> placeholders = new TreeSet<>();
                for (String seg : path.split("/")) {
                    if (seg.startsWith("{") && seg.endsWith("}")) {
                        placeholders.add(seg.substring(1, seg.length() - 1));
                    }
                }
                assertEquals(placeholders, pathParams, () -> "路径占位符与 path 参数不一致：" + method + " " + path);
                String operationId = op.get("operationId") == null ? "" : String.valueOf(op.get("operationId"));
                List<String> tags = new ArrayList<>();
                if (op.get("tags") instanceof List<?> tl) {
                    tl.forEach(t -> tags.add(String.valueOf(t)));
                }
                Op parsed = new Op(method, path, produces, pathParams, queryParams, operationId, tags);
                out.put(parsed.key(), parsed);
            }
        }
        return out;
    }

    static Path repoRoot() {
        Path p = Paths.get("").toAbsolutePath();
        for (int i = 0; i < 6 && p != null; i++) {
            if (Files.isRegularFile(p.resolve("contracts/openapi.yaml"))) {
                return p;
            }
            p = p.getParent();
        }
        throw new IllegalStateException("找不到仓库根目录（contracts/openapi.yaml）：从 " + Paths.get("").toAbsolutePath() + " 向上查找失败");
    }
}
