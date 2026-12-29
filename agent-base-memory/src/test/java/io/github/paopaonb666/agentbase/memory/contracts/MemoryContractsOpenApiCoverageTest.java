package io.github.paopaonb666.agentbase.memory.contracts;

import io.github.paopaonb666.agentbase.entrypoints.server.routes.AgentsRoutes;
import io.github.paopaonb666.agentbase.entrypoints.server.routes.FilesRoutes;
import io.github.paopaonb666.agentbase.entrypoints.server.routes.RunsRoutes;
import io.github.paopaonb666.agentbase.entrypoints.server.routes.SystemRoutes;
import io.github.paopaonb666.agentbase.entrypoints.server.routes.TreeRoutes;
import io.github.paopaonb666.agentbase.entrypoints.server.routes.TriggersRoutes;
import io.github.paopaonb666.agentbase.memory.api.MemoryApiController;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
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

/**
 * 契约门禁（W0，全量）：{@code contracts/openapi.yaml} 与全部 7 个控制器
 * （基座 6 个含 W4 {@link RunsRoutes} + {@link MemoryApiController} 的 {@code /v1/memory*} 13 个端点）
 * 的双向覆盖。
 *
 * <p>本模块（agent-base-memory）同时能看到基座与记忆控制器，因此在此做
 * 全量双向相等；基座模块的 {@code ContractsOpenApiCoverageTest} 用 Spring
 * {@code RequestMappingHandlerMapping} 校验基座 5 个控制器并确认 yaml 登记了
 * 13 个 memory 端点。统计规则：只统计
 * {@code io.github.paopaonb666.agentbase} 包下控制器类的映射注解（含类级
 * {@code @RequestMapping} 前缀与全限定注解），排除异常处理器与 Spring 内部
 * handler。
 */
class MemoryContractsOpenApiCoverageTest {

    private record Op(String method, String path, String produces,
                      Set<String> pathParams, Set<String> queryParams,
                      String operationId, List<String> tags) {
        String key() {
            return method + " " + path + " " + produces;
        }
    }

    private static final List<Class<?>> CONTROLLERS = List.of(
            AgentsRoutes.class, FilesRoutes.class, SystemRoutes.class,
            TreeRoutes.class, TriggersRoutes.class, RunsRoutes.class, MemoryApiController.class);

    @Test
    void openApiMatchesAllControllersIncludingMemoryBidirectionally() throws Exception {
        Path root = repoRoot();
        Map<String, Op> contract = loadContract(root.resolve("contracts/openapi.yaml"));
        Map<String, Op> actual = reflectControllers();

        Set<String> contractKeys = new TreeSet<>(contract.keySet());
        Set<String> actualKeys = new TreeSet<>(actual.keySet());
        Set<String> missingInContract = new TreeSet<>(actualKeys);
        missingInContract.removeAll(contractKeys);
        Set<String> extraInContract = new TreeSet<>(contractKeys);
        extraInContract.removeAll(actualKeys);
        assertTrue(missingInContract.isEmpty(), () -> "代码路由未登记到 contracts/openapi.yaml：" + missingInContract);
        assertTrue(extraInContract.isEmpty(), () -> "contracts/openapi.yaml 多出代码不存在的路由：" + extraInContract);
        assertEquals(contractKeys, actualKeys, "全量路由集合不一致");

        long memoryOps = actual.values().stream().filter(op -> op.path().startsWith("/v1/memory")).count();
        assertEquals(13, memoryOps, "MemoryApiController 应有 13 个端点");

        for (String key : contractKeys) {
            Op c = contract.get(key);
            Op a = actual.get(key);
            assertEquals(a.pathParams(), c.pathParams(), () -> key + " path 参数集合不一致");
            assertEquals(a.queryParams(), c.queryParams(), () -> key + " query 参数集合不一致");
            assertTrue(c.operationId() != null && !c.operationId().isBlank(), () -> "缺少 operationId：" + key);
            assertTrue(c.tags() != null && !c.tags().isEmpty(), () -> "缺少 tags：" + key);
        }
    }

    private static Map<String, Op> reflectControllers() {
        Map<String, Op> out = new LinkedHashMap<>();
        for (Class<?> controller : CONTROLLERS) {
            String prefix = "";
            RequestMapping classMapping = controller.getAnnotation(RequestMapping.class);
            if (classMapping != null) {
                String[] paths = classMapping.path().length > 0 ? classMapping.path() : classMapping.value();
                if (paths.length > 0) {
                    prefix = paths[0];
                }
            }
            for (Method method : controller.getDeclaredMethods()) {
                List<String> httpMethods = new ArrayList<>();
                String[] paths = null;
                String[] produces = null;
                GetMapping get = method.getAnnotation(GetMapping.class);
                PostMapping post = method.getAnnotation(PostMapping.class);
                PutMapping put = method.getAnnotation(PutMapping.class);
                PatchMapping patch = method.getAnnotation(PatchMapping.class);
                DeleteMapping delete = method.getAnnotation(DeleteMapping.class);
                RequestMapping request = method.getAnnotation(RequestMapping.class);
                if (get != null) {
                    httpMethods.add("GET");
                    paths = join(get.path(), get.value());
                    produces = get.produces();
                } else if (post != null) {
                    httpMethods.add("POST");
                    paths = join(post.path(), post.value());
                    produces = post.produces();
                } else if (put != null) {
                    httpMethods.add("PUT");
                    paths = join(put.path(), put.value());
                    produces = put.produces();
                } else if (patch != null) {
                    httpMethods.add("PATCH");
                    paths = join(patch.path(), patch.value());
                    produces = patch.produces();
                } else if (delete != null) {
                    httpMethods.add("DELETE");
                    paths = join(delete.path(), delete.value());
                    produces = delete.produces();
                } else if (request != null) {
                    for (RequestMethod rm : request.method()) {
                        httpMethods.add(rm.name());
                    }
                    paths = join(request.path(), request.value());
                    produces = request.produces();
                }
                if (httpMethods.isEmpty()) {
                    continue;
                }
                if (paths == null || paths.length == 0) {
                    paths = new String[]{""};
                }
                String producesValue;
                if (produces != null && produces.length > 0) {
                    List<String> normalized = new ArrayList<>();
                    for (String p : produces) {
                        normalized.add(normalize(p));
                    }
                    producesValue = String.join(",", new LinkedHashSet<>(normalized));
                } else {
                    producesValue = inferProduces(method);
                }
                Set<String> pathParams = new TreeSet<>();
                Set<String> queryParams = new TreeSet<>();
                for (Parameter parameter : method.getParameters()) {
                    PathVariable pv = parameter.getAnnotation(PathVariable.class);
                    if (pv != null) {
                        pathParams.add(annotationName(pv.value(), pv.name(), parameter.getName()));
                    }
                    RequestParam rp = parameter.getAnnotation(RequestParam.class);
                    if (rp != null && !MultipartFile.class.isAssignableFrom(parameter.getType())) {
                        queryParams.add(annotationName(rp.value(), rp.name(), parameter.getName()));
                    }
                }
                for (String methodPath : paths) {
                    String full = joinPaths(prefix, methodPath);
                    for (String hm : httpMethods) {
                        Op op = new Op(hm, full, producesValue, pathParams, queryParams, "", List.of());
                        out.put(op.key(), op);
                    }
                }
            }
        }
        return out;
    }

    private static String[] join(String[] a, String[] b) {
        if (a != null && a.length > 0) {
            return a;
        }
        return b;
    }

    private static String joinPaths(String prefix, String methodPath) {
        String p = methodPath == null ? "" : methodPath;
        if (prefix == null || prefix.isEmpty()) {
            return p.isEmpty() ? "/" : (p.startsWith("/") ? p : "/" + p);
        }
        String pre = prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix;
        if (p.isEmpty()) {
            return pre.isEmpty() ? "/" : pre;
        }
        return p.startsWith("/") ? pre + p : pre + "/" + p;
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

    private static String inferProduces(Method method) {
        Class<?> rt = method.getReturnType();
        if (rt.getName().equals("org.springframework.web.servlet.mvc.method.annotation.SseEmitter")) {
            return "text/event-stream";
        }
        if (rt.getName().equals("org.springframework.http.ResponseEntity")
                && method.getGenericReturnType().getTypeName().contains("byte[]")) {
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
                        .map(String::valueOf).map(MemoryContractsOpenApiCoverageTest::normalize)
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

    private static Path repoRoot() {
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
