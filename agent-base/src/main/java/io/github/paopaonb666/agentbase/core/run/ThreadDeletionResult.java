package io.github.paopaonb666.agentbase.core.run;

import java.util.List;

/** 线程删除结果：墓碑已写入，列出被取消的 occupying run。 */
public record ThreadDeletionResult(String threadId, List<String> cancelledRunIds) {
    public ThreadDeletionResult {
        cancelledRunIds = cancelledRunIds == null ? List.of() : List.copyOf(cancelledRunIds);
    }
}
