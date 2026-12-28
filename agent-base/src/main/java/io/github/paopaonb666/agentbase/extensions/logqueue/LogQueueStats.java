package io.github.paopaonb666.agentbase.extensions.logqueue;

/** 转发器的累计计数快照（{@code pending} 是瞬时值）。 */
public record LogQueueStats(long published, long dropped, long failures, long pending) {
}
