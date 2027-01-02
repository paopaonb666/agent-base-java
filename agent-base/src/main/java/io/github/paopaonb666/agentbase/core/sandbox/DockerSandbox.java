package io.github.paopaonb666.agentbase.core.sandbox;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Docker 隔离实现：默认无网络、只读根文件系统、内存/PID 上限、非 root、超时强杀。
 * 注意：Docker socket 等价宿主 root 权限，部署方需自行评估信任边界。
 */
public final class DockerSandbox implements SandboxProvider {

    private final String image;

    public DockerSandbox(String image) {
        this.image = image == null || image.isBlank() ? "python:3.12-alpine" : image;
    }

    @Override
    public String id() {
        return "docker";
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
        List<String> cmd = commandFor(id, request);
        long started = System.nanoTime();
        try {
            Process process = new ProcessBuilder(cmd).start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            Thread t1 = Thread.ofVirtual().start(() -> transfer(process.getInputStream(), out));
            Thread t2 = Thread.ofVirtual().start(() -> transfer(process.getErrorStream(), err));
            boolean finished = process.waitFor((long) (request.timeoutSeconds() * 1000), TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                try {
                    new ProcessBuilder("docker", "rm", "-f", id).start().waitFor(5, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                }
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
            throw new SandboxException("docker sandbox 执行失败: " + e.getMessage(), e);
        }
    }

    /** 构造 docker run argv（包内可见供单测锁定隔离参数）。 */
    List<String> commandFor(String id, SandboxRequest request) {
        List<String> cmd = new ArrayList<>();
        cmd.add("docker");
        cmd.add("run");
        cmd.add("--rm");
        cmd.add("--name");
        cmd.add(id);
        cmd.add("--network");
        cmd.add(request.networkEnabled() ? "bridge" : "none");
        if (request.readOnlyFs()) {
            cmd.add("--read-only");
            cmd.add("--tmpfs");
            cmd.add("/tmp:rw,noexec,nosuid,nodev,size=64m");
        }
        // 逃逸防护：丢弃全部 Linux capabilities、禁止提权、隔离 IPC；
        // 非 root（65534）、内存/CPU/PID 上限与只读根文件系统默认开启。
        cmd.add("--cap-drop=ALL");
        cmd.add("--security-opt=no-new-privileges:true");
        cmd.add("--ipc=none");
        cmd.add("--memory");
        cmd.add(request.memoryMb() + "m");
        cmd.add("--cpus");
        cmd.add(String.valueOf(request.cpus()));
        cmd.add("--pids-limit");
        cmd.add("128");
        cmd.add("--ulimit");
        cmd.add("nofile=256:256");
        cmd.add("--user");
        cmd.add("65534:65534");
        for (var e : request.env().entrySet()) {
            cmd.add("-e");
            cmd.add(e.getKey() + "=" + e.getValue());
        }
        cmd.add(image);
        cmd.addAll(request.command());
        return cmd;
    }

    private static void transfer(java.io.InputStream in, java.io.OutputStream out) {
        try (in; out) {
            in.transferTo(out);
        } catch (Exception ignored) {
        }
    }
}
