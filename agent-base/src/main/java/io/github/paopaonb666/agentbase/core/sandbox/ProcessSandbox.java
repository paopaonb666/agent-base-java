package io.github.paopaonb666.agentbase.core.sandbox;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** 受限子进程沙箱（best-effort，非强安全边界）；无 shell 展开、白名单环境、超时强杀。 */
public final class ProcessSandbox implements SandboxProvider {

    @Override
    public String id() {
        return "process";
    }

    @Override
    public boolean isolating() {
        return true;
    }

    @Override
    public SandboxResult execute(SandboxRequest request) {
        if (request.command().isEmpty()) {
            throw new SandboxException("sandbox command 不能为空");
        }
        String id = "sbx_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        long started = System.nanoTime();
        ProcessBuilder pb = new ProcessBuilder(request.command());
        if (request.workDir() != null && !request.workDir().isBlank()) {
            pb.directory(Path.of(request.workDir()).toFile());
        }
        Map<String, String> env = pb.environment();
        env.clear();
        env.put("PATH", System.getenv().getOrDefault("PATH", "/usr/bin:/bin"));
        env.put("HOME", request.workDir() == null ? "/tmp" : request.workDir());
        env.putAll(request.env());
        try {
            Process process = pb.start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            Thread t1 = Thread.ofVirtual().start(() -> transfer(process.getInputStream(), out));
            Thread t2 = Thread.ofVirtual().start(() -> transfer(process.getErrorStream(), err));
            boolean finished = process.waitFor((long) (request.timeoutSeconds() * 1000), TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                t1.join(1000);
                t2.join(1000);
                return new SandboxResult(id, -1, out.toString(StandardCharsets.UTF_8),
                        err.toString(StandardCharsets.UTF_8), true,
                        (System.nanoTime() - started) / 1_000_000);
            }
            t1.join(1000);
            t2.join(1000);
            return new SandboxResult(id, process.exitValue(), out.toString(StandardCharsets.UTF_8),
                    err.toString(StandardCharsets.UTF_8), false,
                    (System.nanoTime() - started) / 1_000_000);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new SandboxException("sandbox 执行失败: " + e.getMessage(), e);
        }
    }

    private static void transfer(java.io.InputStream in, java.io.OutputStream out) {
        try (in; out) {
            in.transferTo(out);
        } catch (Exception ignored) {
        }
    }
}
