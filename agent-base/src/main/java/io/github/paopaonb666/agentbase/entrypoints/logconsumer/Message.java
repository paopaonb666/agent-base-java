package io.github.paopaonb666.agentbase.entrypoints.logconsumer;

/**
 * 一条待处理的投递：{@code deliveryTag} 用于确认 / 重投，{@code body}
 * 是原样的一行。{@code messageId} 是跨重投稳定的消息身份（优先取 broker
 * 的 message_id，缺席时用 body 哈希），用于累计写盘失败次数。
 */
public record Message(long deliveryTag, String body, String messageId) {

    public Message(long deliveryTag, String body) {
        this(deliveryTag, body, "");
    }
}
