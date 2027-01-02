package io.github.paopaonb666.agentbase.toolkit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.governance.GovernanceRuntime;
import io.github.paopaonb666.agentbase.core.policy.ToolRisk;
import io.github.paopaonb666.agentbase.core.sandbox.SandboxException;
import io.github.paopaonb666.agentbase.core.sandbox.SandboxProvider;
import io.github.paopaonb666.agentbase.core.sandbox.SandboxRequest;
import io.github.paopaonb666.agentbase.core.sandbox.SandboxResult;
import io.github.paopaonb666.agentbase.core.security.TenantContext;
import io.github.paopaonb666.agentbase.core.tools.AgentTool;

import java.util.List;
import java.util.Map;

/** python_repl 工具：仅通过 SandboxProvider 执行，绝不走宿主直接执行路径。 */
public final class PythonReplTool implements AgentTool {

    public static final String NAME = "python_repl";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String DESCRIPTION = """
            在隔离沙箱中执行一段 Python 代码并返回标准输出。适合精确计算、
            数据转换或验证短小脚本。

            何时不用：需要访问宿主文件系统、网络或长期驻留进程时不要使用；
            本工具受沙箱超时与资源限制约束，且不会在宿主直接执行。

            Args:
                code: 要执行的 Python 源代码字符串，例如 "print(1 + 2)"。
            """.stripTrailing();

    private final Settings settings;

    public PythonReplTool(Settings settings) {
        this.settings = settings == null ? new Settings() : settings;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return DESCRIPTION;
    }

    @Override
    public ToolSpecification specification() {
        return ToolSpecification.builder()
                .name(NAME)
                .description(DESCRIPTION)
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("code", "要执行的 Python 源代码")
                        .required("code")
                        .build())
                .build();
    }

    @Override
    public ToolRisk risk() {
        return ToolRisk.EXEC;
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public boolean idempotent() {
        return false;
    }

    @Override
    public boolean requiresSandbox() {
        return true;
    }

    @Override
    public String call(String argsJson, ToolContext ctx) throws Exception {
        JsonNode node = (argsJson == null || argsJson.isBlank())
                ? MAPPER.createObjectNode() : MAPPER.readTree(argsJson);
        JsonNode codeNode = node.get("code");
        if (codeNode == null || codeNode.isNull() || codeNode.asText().isBlank()) {
            throw new IllegalArgumentException("缺少必需参数 code：要执行的 Python 源代码");
        }
        SandboxProvider sandbox = GovernanceRuntime.current().sandbox();
        if (!sandbox.isolating()) {
            throw new SandboxException("python_repl 需要隔离沙箱（SANDBOX_PROVIDER=process|docker）");
        }
        var g = settings.governance;
        String tenantId = TenantContext.current().tenantId();
        String runId = ctx != null && ctx.nodeContext() != null
                && ctx.nodeContext().runContext() != null
                && ctx.nodeContext().runContext().runId() != null
                ? ctx.nodeContext().runContext().runId() : "";
        SandboxRequest request = new SandboxRequest(
                tenantId, runId, NAME,
                List.of("python", "-I", "-c", codeNode.asText()),
                null, g.sandboxTimeoutSeconds, g.sandboxMemoryMb, g.sandboxCpus,
                g.sandboxNetwork, true, Map.of());
        SandboxResult result = sandbox.execute(request);
        if (result.timedOut()) {
            throw new SandboxException("python_repl 执行超时（"
                    + Math.max(1, (int) g.sandboxTimeoutSeconds) + "s）");
        }
        String stdout = result.stdout() == null ? "" : result.stdout().stripTrailing();
        String stderr = result.stderr() == null ? "" : result.stderr().stripTrailing();
        if (result.exitCode() != 0) {
            StringBuilder sb = new StringBuilder("exit_code=").append(result.exitCode());
            if (!stderr.isEmpty()) sb.append("\nstderr:\n").append(stderr);
            if (!stdout.isEmpty()) sb.append("\nstdout:\n").append(stdout);
            return sb.toString();
        }
        if (stdout.isEmpty()) {
            return stderr.isEmpty() ? "(无输出)" : stderr;
        }
        return stdout;
    }
}
