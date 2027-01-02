package io.github.paopaonb666.agentbase.core.sandbox;

/** 默认无隔离实现：任何 EXEC 请求都会被拒绝。 */
public final class NoopSandbox implements SandboxProvider {

    @Override
    public String id() {
        return "noop";
    }

    @Override
    public boolean isolating() {
        return false;
    }

    @Override
    public SandboxResult execute(SandboxRequest request) {
        throw new SandboxException("sandbox unavailable: SANDBOX_PROVIDER=noop 拒绝执行 EXEC 工具");
    }
}
