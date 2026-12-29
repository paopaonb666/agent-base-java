package io.github.paopaonb666.agentbase.core.llm;

/** 每次真实 LLM provider 尝试结束的回调（W5 v2 §7.1）；实现不得向调用线程抛异常。 */
@FunctionalInterface
public interface LlmCallObserver {

    void onCallEnd(LlmCallEnd end);
}
