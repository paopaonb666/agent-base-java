package io.github.paopaonb666.agentbase.core.text;

/**
 * token 计量抽象（#339/旧 #2）：上下文预算、压缩触发、成本估算共同
 * 依赖的口径。默认实现是真实 tokenizer（{@link JTokkitTokenCounter}），
 * 字符系数估算保留为降级实现（{@link EstimatingTokenCounter}）。
 */
public interface TokenCounter {

    /** 计一段文本的 token 数；null/空文本返回 0。 */
    int countTokens(String text);

    /**
     * 带 ASCII 系数的变体（目录 #21）：真实 tokenizer 忽略系数（按自身
     * 词表计数）；字符系数估算器用 {@code asciiPerChar} 校准工具结果等
     * JSON/代码文本。默认委托 {@link #countTokens(String)}。
     */
    default int countTokens(String text, double asciiPerChar) {
        return countTokens(text);
    }
}
