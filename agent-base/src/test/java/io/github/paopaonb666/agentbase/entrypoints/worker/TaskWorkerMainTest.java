package io.github.paopaonb666.agentbase.entrypoints.worker;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 独立 worker 主类参数解析（不连 broker 的错误路径）。 */
class TaskWorkerMainTest {

    @Test
    void helpReturnsZero() {
        assertEquals(0, TaskWorkerMain.run(new String[]{"--help"}));
        assertEquals(0, TaskWorkerMain.run(new String[]{"-h"}));
    }

    @Test
    void invalidArgumentsReturnTwo() {
        assertEquals(2, TaskWorkerMain.run(new String[]{"--once"}));
        assertEquals(2, TaskWorkerMain.run(new String[]{"--once", "abc"}));
        assertEquals(2, TaskWorkerMain.run(new String[]{"--once", "0"}));
        assertEquals(2, TaskWorkerMain.run(new String[]{"--once", "-1"}));
        assertEquals(2, TaskWorkerMain.run(new String[]{"--queues"}));
        assertEquals(2, TaskWorkerMain.run(new String[]{"--unknown"}));
    }
}
