package io.github.paopaonb666.agentbase.modules.miner.graph;

/**
 * miner 的中文提示词（ADR-014）——对应 Python 侧
 * {@code modules/miner/prompts.py}，文案逐字复制。
 */
public final class MinerPrompts {

    private MinerPrompts() {}

    public static String scope(String goal, int maxQueries) {
        return """
                你是数据挖掘规划器。用户的挖掘目标：

                %s

                请把它转化为最多 %d 条**互补**的中文搜索查询：不同入选批次、
                不同地域、不同子类（如科技创新领军/哲学社会科学领军/教学名师）各出一条，
                避免同义重复。""".formatted(goal, maxQueries);
    }

    public static String discover(String goal, String snippets, int maxCandidates) {
        return """
                你是实体发现器。挖掘目标：%s

                下面是多条搜索返回的结果摘要（[编号] 标题 / URL / 摘要）：

                %s

                请从这些结果中提取**候选人物**（姓名 + 已知单位 + 支撑该候选的来源链接）。
                纪律：
                - 权威来源优先：政府、高校、科研机构、学会的公示/名单页；论坛帖子、
                  博客、百科讨论页上的名单只作线索，来源链接仍指向最权威的那一条；
                - 非人物实体（机构、政策文件、计划本身）不要列为候选；
                - 最多输出 %d 个。
                （同候选去重与 http/https 链接校验由代码前置强制，目录 #7——不靠
                提示词约束，省两行逐轮重发。）""".formatted(goal, snippets, maxCandidates);
    }

    public static String extract(String name, String unit, String content) {
        return """
                你是严谨的信息抽取器。目标人物：%s（单位线索：%s）。
                只依据正文抽取；纪律：正文没有的字段省略（不输出空串）、不得用常识补齐；
                "导师"仅当出现"师从/导师为/指导教师"表述才填；年份批次按原文
                （如"第三批（2018年）"）；来源权威性（gov/edu 公示 > 机构新闻 > 转载）
                与字段完整度共同决定 confidence（高/中/低）；歧义冲突写 notes。

                %s""".formatted(name, unit, content);
    }
}
