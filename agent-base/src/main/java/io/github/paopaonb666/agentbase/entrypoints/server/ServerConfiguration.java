package io.github.paopaonb666.agentbase.entrypoints.server;

import java.util.Map;

import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.memory.MemoryPlugins;
import io.github.paopaonb666.agentbase.extensions.Observability;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import jakarta.servlet.DispatcherType;

/**
 * 服务装配（对应 Python 侧 {@code create_app} + lifespan）：
 *
 * <ul>
 *   <li>Settings / AgentRuntime / AuthBackend 单例 bean；</li>
 *   <li>CORS / request-id / metrics 过滤器与全局异常处理；</li>
 *   <li>记忆路由注册：MEMORY_ENABLED=true 时经 SPI 发现控制器类并注册
 *       （未启用不注册——HTTP 层 404 语义）；</li>
 *   <li>关闭时：runtime.close()。</li>
 * </ul>
 */
@Configuration
public class ServerConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(ServerConfiguration.class);

    @Bean
    public Settings settings() {
        // 构造期 fail-fast：配置错误拒绝启动。
        return Settings.load(Map.of());
    }

    /** 优雅停机门：Spring 关闭上下文时，依赖关系保证 runtime 先关闭再释放此门。 */
    @Bean(destroyMethod = "close")
    public io.github.paopaonb666.agentbase.core.storage.MySqlPools.ShutdownGate mysqlPoolsShutdownGate() {
        return io.github.paopaonb666.agentbase.core.storage.MySqlPools.expectGracefulShutdown();
    }

    /** 非 Spring 直调重载（测试/脚本），不登记停机门。 */
    public AgentRuntime agentRuntime(Settings settings) {
        return createAgentRuntime(settings);
    }

    @Bean(destroyMethod = "close")
    public AgentRuntime agentRuntime(Settings settings,
                                     io.github.paopaonb666.agentbase.core.storage.MySqlPools.ShutdownGate mysqlPoolsShutdownGate) {
        return createAgentRuntime(settings);
    }

    private AgentRuntime createAgentRuntime(Settings settings) {
        AgentRuntime runtime = AgentRuntime.create(settings);
        Observability.setupLogging(settings.observability.logJson,
                runtime.logQueue() == null ? null : runtime.logQueue().appender());
        Observability.logTracingConfig(settings);
        return runtime;
    }

    /**
     * 事件触发器（ADR-007）：SCHEDULER_ENABLED=true 且有任务声明时装配并启动；
     * 未启用/无声明返回空 holder（/v1/triggers 503，/health 无 scheduler 组件）。
     * 声明非法（SchedulerError）启动快速失败；关闭时 stop 中断循环。
     */
    @Bean(destroyMethod = "stop")
    public io.github.paopaonb666.agentbase.extensions.scheduler.SchedulerHolder schedulerHolder(
            Settings settings, AgentRuntime runtime) {
        io.github.paopaonb666.agentbase.extensions.scheduler.Scheduler scheduler =
                io.github.paopaonb666.agentbase.extensions.scheduler.Scheduler.build(settings, runtime);
        if (scheduler != null) {
            scheduler.start();
        }
        return new io.github.paopaonb666.agentbase.extensions.scheduler.SchedulerHolder(scheduler);
    }

    /**
     * 内嵌任务 worker（D1=A，WP3）：TASK_QUEUE_ENABLED=true 且
     * TASK_QUEUE_EMBEDDED_WORKER=true 时启动；关闭时先停 worker 再关运行时
     * （destroyMethod 顺序由 Spring 依赖关系保证：worker 依赖 runtime）。
     */
    @Bean(destroyMethod = "stop")
    public io.github.paopaonb666.agentbase.extensions.taskqueue.TaskWorker taskWorker(
            Settings settings, AgentRuntime runtime) {
        if (runtime.taskQueue() == null || !settings.taskQueue.embeddedWorker) {
            return null;
        }
        var worker = new io.github.paopaonb666.agentbase.extensions.taskqueue.TaskWorker(
                settings.taskQueue, runtime.taskQueue(), runtime.threadIndex(),
                io.github.paopaonb666.agentbase.extensions.taskqueue.TaskHandlers.build(runtime));
        try {
            worker.start();
        } catch (RuntimeException e) {
            LOG.warn("task-worker: 启动失败（任务队列不可用，API 继续服务）：{}", e.toString());
        }
        return worker;
    }

    /**
     * app 侧 outbox relay（W3 v3 §6.3）：仅 queue 模式且 RUN_OUTBOX_RELAY_ENABLED=true
     * 时启动兜底 relay；inline 模式不建任何 Run 引擎线程。broker 不可达时
     * 后台重试并由 /health run_outbox 报 degraded。
     */
    @Bean(destroyMethod = "close")
    public io.github.paopaonb666.agentbase.core.run.RunRelayRunner runOutboxRelay(
            Settings settings, AgentRuntime runtime) {
        if (!"queue".equals(settings.run.executionMode)
                || !settings.run.outboxRelayEnabled
                || runtime.runStore() == null
                || settings.run.queueUrl.value().isBlank()) {
            return null;
        }
        var publisher = new io.github.paopaonb666.agentbase.extensions.runqueue.RunQueuePublisher(
                settings.run);
        var relay = new io.github.paopaonb666.agentbase.core.run.RunOutboxRelay(
                runtime.runStore(), publisher, "app-relay-" + java.util.UUID.randomUUID(), 50);
        var runner = new io.github.paopaonb666.agentbase.core.run.RunRelayRunner(relay, 1_000L,
                publisher);
        runner.start();
        return runner;
    }

    /** inline 模式 run 执行器（W4）：queue 模式也建 bean 但 submit 为 no-op。 */
    @Bean(destroyMethod = "close")
    public io.github.paopaonb666.agentbase.entrypoints.server.RunInlineDispatcher runInlineDispatcher(
            Settings settings, AgentRuntime runtime) {
        if (runtime.runStore() == null) {
            return null;
        }
        return new io.github.paopaonb666.agentbase.entrypoints.server.RunInlineDispatcher(
                settings, runtime, runtime.runStore());
    }

    @Bean
    public AuthBackends.AuthBackend authBackend(Settings settings, AgentRuntime runtime) {
        if ("api_key".equalsIgnoreCase(settings.governance.authMode)
                || "api-key".equalsIgnoreCase(settings.governance.authMode)) {
            return new AuthBackends.ApiKeyAuth(settings);
        }
        if ("jwt".equalsIgnoreCase(settings.governance.authMode)) {
            return new JwtAuth();
        }
        // nonce 重放缓存容量来自 MEMORY_AUTH_REPLAY_CACHE_LIMIT（#207）；
        // Redis 装配时指纹跨 worker 共享（ADR-012），缺席回退进程内 LRU。
        return new AuthBackends.HmacHeaderAuth(settings.memory.authReplayCacheLimit, runtime.redis());
    }

    /** 身份/租户统一入口过滤器（API Key 模式解析 Bearer；HMAC 只设默认租户）。 */
    @Bean
    public FilterRegistrationBean<IdentityFilter> identityFilter(Settings settings,
                                                                 AuthBackends.AuthBackend authBackend) {
        FilterRegistrationBean<IdentityFilter> registration = new FilterRegistrationBean<>();
        registration.setFilter(new IdentityFilter(settings, authBackend));
        registration.addUrlPatterns("/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE - 1);
        return registration;
    }

    /** CORS（对应 Python CORSMiddleware）：origins 来自 CORS_ORIGINS。 */
    @Bean
    public WebMvcConfigurer corsConfigurer(Settings settings) {
        return new WebMvcConfigurer() {
            @Override
            public void addCorsMappings(CorsRegistry registry) {
                registry.addMapping("/**")
                        .allowedOrigins(settings.corsOrigins.toArray(String[]::new))
                        // 路由面方法集：GET/POST/DELETE/PATCH（PATCH=memory 记忆
                        // 保留/停用等端点，浏览器端预检硬依赖）+ HEAD/OPTIONS
                        // 供预检与探测。收窄自 "*"（Python 侧仍为 *，差异登记
                        // #315）。
                        .allowedMethods("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")
                        .allowedHeaders("Authorization", "Content-Type", "Accept",
                                "X-Request-ID", "X-User-Id", "X-User-Sig", "X-Tenant-Id",
                                "X-User-Timestamp", "X-User-Nonce", "Idempotency-Key",
                                "Last-Event-ID")
                        // #227：前端消费端要读的两个响应头——X-Request-ID（排障
                        // 关联）与 Retry-After（429/409 的重试等待秒数）跨源可见。
                        .exposedHeaders("X-Request-ID", "Retry-After")
                        .allowCredentials(false);
            }
        };
    }

    /** 声明式权限拦截器（@RequiresPermission）。 */
    @Bean
    public WebMvcConfigurer permissionInterceptorConfigurer() {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(org.springframework.web.servlet.config.annotation.InterceptorRegistry registry) {
                registry.addInterceptor(new PermissionInterceptor()).addPathPatterns("/**");
            }
        };
    }

    /** request-id + metrics 过滤器（顺序：先 request-id 后 metrics）。 */
    @Bean
    public FilterRegistrationBean<WebFilters.RequestIdFilter> requestIdFilter(Settings settings) {
        FilterRegistrationBean<WebFilters.RequestIdFilter> registration = new FilterRegistrationBean<>();
        registration.setFilter(new WebFilters.RequestIdFilter());
        registration.addUrlPatterns("/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }

    /** 请求体上限过滤器（WP2 条目 86）：按端点收紧，超限 413。 */
    @Bean
    public FilterRegistrationBean<MiddlewareFilters.BodyLimitFilter> bodyLimitFilter() {
        FilterRegistrationBean<MiddlewareFilters.BodyLimitFilter> registration = new FilterRegistrationBean<>();
        registration.setFilter(new MiddlewareFilters.BodyLimitFilter());
        registration.addUrlPatterns("/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 1);
        return registration;
    }

    /** 限流过滤器（WP1，默认关闭）：认证前按 X-User-Id + 归一化路径做令牌桶。 */
    @Bean
    public FilterRegistrationBean<MiddlewareFilters.RateLimitFilter> rateLimitFilter(
            Settings settings, AgentRuntime runtime) {
        FilterRegistrationBean<MiddlewareFilters.RateLimitFilter> registration = new FilterRegistrationBean<>();
        registration.setFilter(new MiddlewareFilters.RateLimitFilter(settings, runtime.redis()));
        registration.addUrlPatterns("/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 2);
        return registration;
    }

    /** 幂等过滤器（WP1，默认关闭）：受保护写请求按 Idempotency-Key 占位。 */
    @Bean
    public FilterRegistrationBean<MiddlewareFilters.IdempotencyFilter> idempotencyFilter(
            Settings settings, AgentRuntime runtime) {
        FilterRegistrationBean<MiddlewareFilters.IdempotencyFilter> registration = new FilterRegistrationBean<>();
        registration.setFilter(new MiddlewareFilters.IdempotencyFilter(settings, runtime.redis()));
        registration.addUrlPatterns("/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 3);
        return registration;
    }

    @Bean
    public FilterRegistrationBean<WebFilters.MetricsFilter> metricsFilter(Settings settings) {
        FilterRegistrationBean<WebFilters.MetricsFilter> registration = new FilterRegistrationBean<>();
        registration.setFilter(new WebFilters.MetricsFilter(
                settings.observability.slowRequestThresholdSeconds));
        registration.addUrlPatterns("/*");
        // 异步请求（SSE）的收口观测依赖容器在流终态重入 ASYNC dispatch
        //（review C-P3）——缺省只挂 REQUEST 时 filter 看不到流结束。
        registration.setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ASYNC);
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 4);
        return registration;
    }

    /**
     * 记忆路由注册（对应 load_memory_routers）：MEMORY_ENABLED=true 时经
     * SPI 发现控制器并在容器<b>最早期</b>注册 bean 定义（控制器构造器
     * 参数由 Spring 自动装配）——晚期注册会错过 RequestMappingHandlerMapping
     * 的扫描。装配失败降级为不挂载（/v1/memory 404，服务照常启动），
     * 对齐 Python 的容错语义。未启用时不注册（404 语义）。
     */
    @Bean
    public static org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor
            memoryControllerRegistrar() {
        return new org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor() {
            @Override
            public void postProcessBeanDefinitionRegistry(
                    org.springframework.beans.factory.support.BeanDefinitionRegistry registry) {
                Settings settings = Settings.load(Map.of());
                if (!settings.memory.enabled) {
                    return;
                }
                try {
                    for (Class<?> controller : MemoryPlugins.loadRouteControllers()) {
                        registry.registerBeanDefinition(controller.getName(),
                                org.springframework.beans.factory.support.BeanDefinitionBuilder
                                        .genericBeanDefinition(controller).getBeanDefinition());
                    }
                } catch (MemoryPlugins.MemoryPluginError e) {
                    LOG.warn("memory: 管理路由装配失败（/v1/memory 不可用，服务继续）：{}", e.toString());
                }
            }

            @Override
            public void postProcessBeanFactory(
                    org.springframework.beans.factory.config.ConfigurableListableBeanFactory beanFactory) {
                // 不修改 bean 定义。
            }
        };
    }
}
