package io.github.paopaonb666.agentbase.extensions.scheduler;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.core.config.Settings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * 进程内事件触发器（ADR-007，Loop 3）：定时任务 + webhook 手动触发。
 *
 * <p>零新依赖：调度只支持 {@code {"every_seconds": N}} 与
 * {@code {"daily_at": "HH:MM"}} 两种表达；任务类型是进程内注册表
 * （{@link JobRunners}）。失败退避：连续失败按 {@code base * 2^(n-1)}
 * 指数退避（封顶 1h），成功重置；连续失败计数进 {@link #status()}。
 * 单进程口径：多 worker 部署会重复触发，用 {@code SCHEDULER_ENABLED=false}
 * 关闭并保留外部 cron + {@code POST /v1/triggers/{job}}。
 */
public final class Scheduler {

    private static final Logger LOG = LoggerFactory.getLogger(Scheduler.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern NAME_RE = Pattern.compile("^[a-z][a-z0-9_]*$");
    private static final Pattern DAILY_AT_RE = Pattern.compile("^([01]?\\d|2[0-3]):([0-5]\\d)$");
    private static final double BACKOFF_BASE_SECONDS = 30.0;
    private static final double BACKOFF_MAX_SECONDS = 3600.0;

    private static final class JobState {
        final SchedulerJob job;
        int consecutiveFailures = 0;
        Double lastRunAt = null;
        String lastOutcome = "pending";
        String lastError = "";

        JobState(SchedulerJob job) {
            this.job = job;
        }
    }

    private final AgentRuntime runtime;
    private final Map<String, JobState> states = new LinkedHashMap<>();
    private final List<Thread> loopThreads = new ArrayList<>();
    private final Map<String, ReentrantLock> jobLocks = new ConcurrentHashMap<>();
    private final ExecutorService triggerExecutor;
    private volatile boolean running = false;

    public Scheduler(AgentRuntime runtime, List<SchedulerJob> jobs) {
        this.runtime = runtime;
        for (SchedulerJob job : jobs) {
            states.put(job.name(), new JobState(job));
        }
        this.triggerExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "scheduler-trigger");
            t.setDaemon(true);
            return t;
        });
    }

    public List<SchedulerJob> jobs() {
        List<SchedulerJob> out = new ArrayList<>(states.size());
        for (JobState state : states.values()) {
            out.add(state.job);
        }
        return out;
    }

    /** 启动各任务循环（幂等：重复调用不叠加任务）。 */
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        for (JobState state : states.values()) {
            Thread thread = new Thread(() -> loop(state), "scheduler-" + state.job.name());
            thread.setDaemon(true);
            loopThreads.add(thread);
            thread.start();
        }
        LOG.info("scheduler: 已启动 {} 个任务：{}", states.size(), new ArrayList<>(states.keySet()));
    }

    /** 停止循环与触发执行器（中断在途任务，有界等待退出）。 */
    public synchronized void stop() {
        running = false;
        for (Thread thread : loopThreads) {
            thread.interrupt();
        }
        for (Thread thread : loopThreads) {
            try {
                thread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        loopThreads.clear();
        triggerExecutor.shutdownNow();
        try {
            triggerExecutor.awaitTermination(1, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 立即执行一次（webhook 入口用）；返回是否命中任务。经后台线程调度
     * 并立即返回——执行结果看日志与 {@link #status()}。
     */
    public boolean trigger(String jobName) {
        JobState state = states.get(jobName);
        if (state == null) {
            return false;
        }
        try {
            triggerExecutor.submit(() -> executeGuarded(state));
        } catch (RejectedExecutionException e) {
            LOG.warn("scheduler: 任务 {} 触发被拒绝（调度器已停止）", jobName);
        }
        return true;
    }

    /** 任务状态摘要（/health 消费：连续失败>0 即非 ok）。 */
    public Map<String, Object> status() {
        Map<String, Object> jobs = new LinkedHashMap<>();
        for (JobState state : states.values()) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("type", state.job.type());
            view.put("last_outcome", state.lastOutcome);
            view.put("last_run_at", state.lastRunAt);
            view.put("consecutive_failures", state.consecutiveFailures);
            view.put("last_error", state.lastError == null ? ""
                    : state.lastError.substring(0, Math.min(200, state.lastError.length())));
            jobs.put(state.job.name(), view);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("running", running);
        out.put("jobs", jobs);
        return out;
    }

    /** /health 组件口径：ok（全部正常）/ degraded（有连续失败或未运行）。 */
    public String health() {
        if (!running && !states.isEmpty()) {
            return "degraded";
        }
        for (JobState state : states.values()) {
            if (state.consecutiveFailures > 0) {
                return "degraded";
            }
        }
        return "ok";
    }

    private void loop(JobState state) {
        while (running) {
            double delay = nextDelay(state.job.schedule(), LocalDateTime.now());
            try {
                Thread.sleep((long) (delay * 1000.0));
            } catch (InterruptedException e) {
                return;
            }
            if (!running) {
                return;
            }
            executeGuarded(state);
            if (state.consecutiveFailures > 0) {
                double backoff = Math.min(
                        BACKOFF_BASE_SECONDS * Math.pow(2, state.consecutiveFailures - 1),
                        BACKOFF_MAX_SECONDS);
                LOG.warn("scheduler: 任务 {} 连续失败 {} 次，退避 {}s", state.job.name(),
                        state.consecutiveFailures, String.format(java.util.Locale.ROOT, "%.0f", backoff));
                try {
                    Thread.sleep((long) (backoff * 1000.0));
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    /** per-job 互斥：定时循环与手动触发共用，单进程内防同一任务重入。 */
    private void executeGuarded(JobState state) {
        ReentrantLock lock = jobLocks.computeIfAbsent(state.job.name(), k -> new ReentrantLock());
        if (!lock.tryLock()) {
            LOG.info("scheduler: 任务 {} 上一轮仍在跑，跳过本次触发", state.job.name());
            return;
        }
        try {
            execute(state);
        } finally {
            lock.unlock();
        }
    }

    private void execute(JobState state) {
        SchedulerJob job = state.job;
        state.lastRunAt = System.currentTimeMillis() / 1000.0;
        var taskQueue = runtime.taskQueue();
        if (taskQueue != null && taskQueue.supports("scheduler")) {
            try {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("job_name", job.name());
                payload.put("job_type", job.type());
                payload.put("params", job.params());
                Map<String, String> headers = new LinkedHashMap<>();
                String rid = io.github.paopaonb666.agentbase.extensions.Observability.requestId();
                String trace = io.github.paopaonb666.agentbase.extensions.Observability.traceId();
                if (!rid.isEmpty()) {
                    headers.put("request_id", rid);
                }
                if (!trace.isEmpty()) {
                    headers.put("trace_id", trace);
                }
                taskQueue.publish("scheduler", payload, headers);
                state.consecutiveFailures = 0;
                state.lastOutcome = "queued";
                state.lastError = "";
                LOG.info("scheduler: 任务 {} 已入队", job.name());
                return;
            } catch (Exception e) {
                LOG.warn("scheduler: 任务 {} 入队失败，回退进程内执行", job.name(), e);
            }
        }
        JobRunners.JobRunner runner = JobRunners.get(job.type());
        try {
            Object result = runner.run(runtime, job.params());
            state.consecutiveFailures = 0;
            state.lastOutcome = "ok";
            state.lastError = "";
            LOG.info("scheduler: 任务 {} 完成：{}", job.name(), result);
        } catch (Exception e) {
            state.consecutiveFailures++;
            state.lastOutcome = "error";
            state.lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
            LOG.warn("scheduler: 任务 {} 失败：{}", job.name(), state.lastError);
        }
    }

    // ── 声明解析 / 调度计算 ─────────────────────────────────────────────

    /** 解析 {@code SCHEDULER_JOBS_JSON}（JSON 数组）；空串返回空表。 */
    public static List<SchedulerJob> parseJobs(String jobsJson) {
        String text = jobsJson == null ? "" : jobsJson.strip();
        if (text.isEmpty()) {
            return List.of();
        }
        JsonNode raw;
        try {
            raw = MAPPER.readTree(text);
        } catch (Exception e) {
            throw new SchedulerError("SCHEDULER_JOBS_JSON 不是合法 JSON：" + e.getMessage());
        }
        if (raw == null || !raw.isArray()) {
            throw new SchedulerError("SCHEDULER_JOBS_JSON 必须是 JSON 数组");
        }
        List<SchedulerJob> jobs = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < raw.size(); i++) {
            JsonNode item = raw.get(i);
            if (item == null || !item.isObject()) {
                throw new SchedulerError("任务 #" + i + " 不是对象：" + item);
            }
            String name = item.has("name") && !item.get("name").isNull()
                    ? item.get("name").asText("").strip() : "";
            String type = item.has("type") && !item.get("type").isNull()
                    ? item.get("type").asText("").strip() : "";
            JsonNode scheduleNode = item.get("schedule");
            JsonNode paramsNode = item.get("params");
            if (name.isEmpty() || !NAME_RE.matcher(name).matches()) {
                throw new SchedulerError("任务 #" + i + " 名字非法（^[a-z][a-z0-9_]*$）：'" + name + "'");
            }
            if (seen.contains(name)) {
                throw new SchedulerError("任务名字重复：'" + name + "'");
            }
            if (!JobRunners.has(type)) {
                throw new SchedulerError("任务 '" + name + "' 的类型未注册：'" + type
                        + "'；已注册：" + JobRunners.names());
            }
            if (scheduleNode == null || !scheduleNode.isObject()) {
                throw new SchedulerError("任务 '" + name + "' 的调度非法：" + scheduleNode
                        + "（应为 {\"every_seconds\": N} 或 {\"daily_at\": \"HH:MM\"}）");
            }
            Map<String, Object> schedule = MAPPER.convertValue(scheduleNode,
                    new TypeReference<Map<String, Object>>() {});
            if (!validateSchedule(schedule)) {
                throw new SchedulerError("任务 '" + name + "' 的调度非法：" + schedule
                        + "（应为 {\"every_seconds\": N} 或 {\"daily_at\": \"HH:MM\"}）");
            }
            Map<String, Object> params = new LinkedHashMap<>();
            if (paramsNode != null && !paramsNode.isNull()) {
                if (!paramsNode.isObject()) {
                    throw new SchedulerError("任务 '" + name + "' 的 params 必须是对象：" + paramsNode);
                }
                params = MAPPER.convertValue(paramsNode,
                        new TypeReference<Map<String, Object>>() {});
            }
            seen.add(name);
            jobs.add(new SchedulerJob(name, type, schedule, params));
        }
        return jobs;
    }

    private static boolean validateSchedule(Map<String, Object> schedule) {
        Object every = schedule.get("every_seconds");
        if (every instanceof Number n && !(every instanceof Boolean) && n.doubleValue() > 0) {
            return true;
        }
        Object daily = schedule.get("daily_at");
        return daily instanceof String s && DAILY_AT_RE.matcher(s.strip()).matches();
    }

    /** 距离下一次触发的秒数（interval 直读；daily 算到下一个 HH:MM）。 */
    public static double nextDelay(Map<String, Object> schedule, LocalDateTime now) {
        Object every = schedule.get("every_seconds");
        if (every instanceof Number n) {
            return n.doubleValue();
        }
        String daily = String.valueOf(schedule.get("daily_at")).strip();
        String[] parts = daily.split(":");
        int hour = Integer.parseInt(parts[0]);
        int minute = Integer.parseInt(parts[1]);
        LocalDateTime candidate = now.withHour(hour).withMinute(minute).withSecond(0).withNano(0);
        if (!candidate.isAfter(now)) {
            candidate = candidate.plusDays(1);
        }
        return Math.max(0.0, Duration.between(now, candidate).toMillis() / 1000.0);
    }

    /** 按 settings 装配调度器：未启用返回 null；声明非法启动失败。 */
    public static Scheduler build(Settings settings, AgentRuntime runtime) {
        if (!settings.scheduler.enabled) {
            return null;
        }
        List<SchedulerJob> jobs = parseJobs(settings.scheduler.jobsJson);
        if (jobs.isEmpty()) {
            LOG.info("scheduler: SCHEDULER_ENABLED=true 但没有任务声明，空转关闭");
            return null;
        }
        return new Scheduler(runtime, jobs);
    }
}
