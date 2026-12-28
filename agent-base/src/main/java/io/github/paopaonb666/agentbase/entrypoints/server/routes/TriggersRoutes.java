package io.github.paopaonb666.agentbase.entrypoints.server.routes;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.github.paopaonb666.agentbase.core.AgentRuntime;
import io.github.paopaonb666.agentbase.entrypoints.server.AuthBackends;
import io.github.paopaonb666.agentbase.entrypoints.server.ErrorCode;
import io.github.paopaonb666.agentbase.entrypoints.server.HttpError;
import io.github.paopaonb666.agentbase.extensions.scheduler.Scheduler;
import io.github.paopaonb666.agentbase.extensions.scheduler.SchedulerHolder;
import io.github.paopaonb666.agentbase.extensions.scheduler.SchedulerJob;

/**
 * 事件触发端点（ADR-007，Loop 3）：手动/webhook 触发已声明的调度任务。
 * 对应 Python 侧 {@code routes/triggers.py}。
 *
 * <p>外部系统（cron、CI、业务回调）经 {@code POST /v1/triggers/{job_name}}
 * 触发服务端立即执行一次任务——与进程内调度器共用同一份任务声明
 * （{@code SCHEDULER_JOBS_JSON}）。执行异步进行，端点立即返回；结果看
 * 日志与 {@code /health} 的 scheduler 组件。调度器未启用时端点 503
 * （任务声明不存在），未知名 404。
 */
@RestController
@RequestMapping("/v1/triggers")
public class TriggersRoutes {

    private static final Pattern JOB_NAME_RE = Pattern.compile("^[a-z][a-z0-9_]*$");
    private static final int JOB_NAME_MAX_LENGTH = 64;

    private final AgentRuntime runtime;
    private final AuthBackends.AuthBackend auth;
    private final SchedulerHolder schedulerHolder;

    public TriggersRoutes(AgentRuntime runtime, AuthBackends.AuthBackend auth,
                          SchedulerHolder schedulerHolder) {
        this.runtime = runtime;
        this.auth = auth;
        this.schedulerHolder = schedulerHolder;
    }

    @PostMapping("/{job_name}")
    public Map<String, Object> triggerJob(
            @PathVariable("job_name") String jobName,
            @RequestHeader(value = "X-User-Id", required = false) String userIdHeader,
            @RequestHeader(value = "X-User-Sig", required = false) String sigHeader,
            @RequestHeader(value = "X-User-Timestamp", required = false) String tsHeader,
            @RequestHeader(value = "X-User-Nonce", required = false) String nonceHeader) {
        auth.authenticate(userIdHeader, sigHeader, tsHeader, nonceHeader, runtime.settings());
        if (jobName == null || jobName.length() > JOB_NAME_MAX_LENGTH
                || !JOB_NAME_RE.matcher(jobName).matches()) {
            throw new HttpError(422, ErrorCode.VALIDATION,
                    "job_name 格式非法（^[a-z][a-z0-9_]*$，≤64 字符）");
        }
        Scheduler scheduler = schedulerHolder == null ? null : schedulerHolder.scheduler();
        if (scheduler == null) {
            throw new HttpError(503, ErrorCode.MODULE_UNAVAILABLE,
                    "调度器未启用（SCHEDULER_ENABLED=false 或无任务声明）");
        }
        if (!scheduler.trigger(jobName)) {
            StringBuilder names = new StringBuilder();
            for (SchedulerJob job : scheduler.jobs()) {
                if (names.length() > 0) {
                    names.append(", ");
                }
                names.append(job.name());
            }
            throw new HttpError(404, ErrorCode.NOT_FOUND,
                    "未声明的任务 '" + jobName + "'；已声明：[" + names + "]");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("triggered", jobName);
        body.put("status", "scheduled");
        return body;
    }
}
