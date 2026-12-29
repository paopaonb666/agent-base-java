package io.github.paopaonb666.agentbase.core.run;

/** Load 时游标 next 指向当前图定义不存在的节点（W2 v3 §2.2）。 */
public final class RunCursorNodeRemovedException extends RuntimeException {
    private final String nodeName;

    public RunCursorNodeRemovedException(String nodeName) {
        super("cursor node removed: " + nodeName);
        this.nodeName = nodeName;
    }

    public String nodeName() {
        return nodeName;
    }
}
