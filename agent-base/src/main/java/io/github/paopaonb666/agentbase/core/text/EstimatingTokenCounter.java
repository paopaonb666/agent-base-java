package io.github.paopaonb666.agentbase.core.text;

/**
 * 字符系数估算（降级实现，原 {@code ContextEngine.estimateTokens}）：
 * DeepSeek 系 tokenizer 的经验值——中文约 0.6 token/字，ASCII 约
 * 0.25 token/字符（~4 字符/token）。估算宁大勿小——宁可早修剪也不要
 * 静默撑爆上下文。真实 tokenizer 可用时的误差仍达 ±30%（#339），
 * 仅作为 jtokkit 不可用时的兜底与测试的确定性口径。
 */
public final class EstimatingTokenCounter implements TokenCounter {

    public static final EstimatingTokenCounter INSTANCE = new EstimatingTokenCounter();

    private static final double CJK_TOKEN_PER_CHAR = 0.6;
    private static final double ASCII_TOKEN_PER_CHAR = 0.25;

    /**
     * CJK 判定区段（0.6 中文系数，目录 C2）：统一表意文字及其扩展/兼容区、
     * CJK 标点、日文假名、韩文音节、全角形式。此前只认 U+4E00-9FFF——
     * 中文标点（，。）与全角字符按 ASCII 0.25 计，标点在中文文本中占比
     * 可观，系统性低估违背"宁大勿小"。
     */
    private static final int[][] CJK_RANGES = {
            {0x3000, 0x303F}, // CJK 标点符号（，。、《》）
            {0x3040, 0x30FF}, // 日文假名
            {0x3400, 0x4DBF}, // CJK 扩展 A
            {0x4E00, 0x9FFF}, // CJK 统一表意文字
            {0xAC00, 0xD7A3}, // 韩文音节
            {0xF900, 0xFAFF}, // CJK 兼容表意文字
            {0xFF00, 0xFFEF}, // 全角形式（！？ＡＢ１２）
    };

    private EstimatingTokenCounter() {}

    @Override
    public int countTokens(String text) {
        return countTokens(text, ASCII_TOKEN_PER_CHAR);
    }

    @Override
    public int countTokens(String text, double asciiPerChar) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int cjk = 0;
        int length = 0;
        for (int i = 0; i < text.length(); ) {
            int codePoint = text.codePointAt(i);
            i += Character.charCount(codePoint);
            length++;
            if (isCjk(codePoint)) {
                cjk++;
            }
        }
        return (int) (cjk * CJK_TOKEN_PER_CHAR + (length - cjk) * asciiPerChar);
    }

    private static boolean isCjk(int codePoint) {
        for (int[] range : CJK_RANGES) {
            if (codePoint >= range[0] && codePoint <= range[1]) {
                return true;
            }
        }
        return false;
    }
}
