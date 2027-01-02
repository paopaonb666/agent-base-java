package io.github.paopaonb666.agentbase.core.llm;

/** LLM provider 适配 SPI：按 provider 名构建 ModelRuntime；可注册自定义适配器。 */
public interface ProviderAdapter {

    String id();

    boolean supports(String provider);

    ModelRuntime build(ProviderRequest request);
}
