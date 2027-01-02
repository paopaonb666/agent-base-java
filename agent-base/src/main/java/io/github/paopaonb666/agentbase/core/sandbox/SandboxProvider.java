package io.github.paopaonb666.agentbase.core.sandbox;

/** 执行隔离 SPI：EXEC 类工具必须由非 noop provider 执行。 */
public interface SandboxProvider {

    String id();

    boolean isolating();

    SandboxResult execute(SandboxRequest request);
}
