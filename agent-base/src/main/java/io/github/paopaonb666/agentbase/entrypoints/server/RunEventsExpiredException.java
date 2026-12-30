package io.github.paopaonb666.agentbase.entrypoints.server;

/** W4 /events 水位裁剪：after_seq 早于 events_pruned_before_seq → 410 events_expired。 */
public final class RunEventsExpiredException extends RuntimeException {

    private final long prunedBeforeSeq;

    public RunEventsExpiredException(long prunedBeforeSeq) {
        super("events_expired: 事件已被裁剪（pruned_before_seq=" + prunedBeforeSeq + "）");
        this.prunedBeforeSeq = prunedBeforeSeq;
    }

    public long prunedBeforeSeq() {
        return prunedBeforeSeq;
    }
}
