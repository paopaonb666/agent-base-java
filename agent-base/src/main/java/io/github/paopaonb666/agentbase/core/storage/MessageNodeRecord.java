package io.github.paopaonb666.agentbase.core.storage;

/**
 * 会话消息树的一个节点（ADR-013，对应 Python 侧 {@code models.py} 的
 * {@code MessageNode} dataclass）：append-only + 软删除。
 *
 * <p>{@code content} 存文本；多段 content（多模态 image_url 等）以 JSON 形态
 * 存进 {@code content} 且 {@code contentJson=true}——物化重建消息时需要完整
 * 保真，前端展示仍用提取文本 + {@code attachmentsJson}。{@code toolCallsJson}
 * 是 AI 消息的调用清单（tool 消息靠 {@code toolCallId} 配对）；{@code seq}
 * 是线程内单调序号（同线程唯一，前端稳定排序的依据）。活跃叶子指针存在
 * 独立的 {@code tree_pointers} 表（不动 thread_index 的 schema——活跃分支
 * 指针必须持久化，这是 HF chat-ui 的教训）。
 *
 * @param nodeId          节点 id（uuid4 hex32，与 memory_id 同风格）
 * @param threadId        带模块前缀的完整线程 id
 * @param parentId        父节点 id；根为 null
 * @param role            消息角色：human / ai / tool
 * @param content         内容文本（多段时为 JSON 数组，见 {@code contentJson}）
 * @param contentJson     content 是否为 JSON 多段形态
 * @param toolCallsJson   AI 消息的工具调用清单（JSON 数组）
 * @param toolCallId      tool 消息对应的调用 id
 * @param name            tool 消息的工具名
 * @param status          tool 消息的执行状态（success/error）
 * @param attachmentsJson human 消息的附件元数据（JSON 数组）
 * @param label           维护标签（重命名）
 * @param starred         星标
 * @param archived        归档
 * @param createdAt       创建时刻（epoch 秒）
 * @param seq             线程内单调序号（锁内 MAX+1 分配）
 * @param deletedAt       软删时刻；null 表示存活
 * @param msgId           来源消息 id（langgraph 进 state 时分配）：物化重建
 *                        消息时原样带回（id 稳定 → checkpointer 的消息身份
 *                        稳定），尾部追加与状态比对全部按 id 精确匹配，
 *                        不依赖内容（"重新生成出两条相同回复"的内容歧义
 *                        不存在）
 */
public record MessageNodeRecord(
        String nodeId,
        String threadId,
        String parentId,
        String role,
        String content,
        boolean contentJson,
        String toolCallsJson,
        String toolCallId,
        String name,
        String status,
        String attachmentsJson,
        String label,
        boolean starred,
        boolean archived,
        double createdAt,
        int seq,
        Double deletedAt,
        String msgId) {

    /** {@code deletedAt} 缺省的便捷构造（新建节点的常态）。 */
    public static MessageNodeRecord alive(String nodeId, String threadId, String parentId,
                                          String role, String content, boolean contentJson,
                                          String toolCallsJson, String toolCallId, String name,
                                          String status, String attachmentsJson, String label,
                                          boolean starred, boolean archived, double createdAt,
                                          int seq, String msgId) {
        return new MessageNodeRecord(nodeId, threadId, parentId, role, content, contentJson,
                toolCallsJson, toolCallId, name, status, attachmentsJson, label, starred,
                archived, createdAt, seq, null, msgId);
    }

    /** 软删状态（对应 Python {@code deleted} property）。 */
    public boolean deleted() {
        return deletedAt != null;
    }

    /** 携带者风格的字段覆盖（对应 Python {@code dataclasses.replace}）。 */
    public MessageNodeRecord withMsgId(String newMsgId) {
        return new MessageNodeRecord(nodeId, threadId, parentId, role, content, contentJson,
                toolCallsJson, toolCallId, name, status, attachmentsJson, label, starred,
                archived, createdAt, seq, deletedAt, newMsgId);
    }
}
