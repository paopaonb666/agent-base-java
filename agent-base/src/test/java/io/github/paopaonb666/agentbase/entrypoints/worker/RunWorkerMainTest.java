package io.github.paopaonb666.agentbase.entrypoints.worker;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** W3 RunWorkerMain CLI 契约。 */
class RunWorkerMainTest {

    @Test
    void helpReturnsZeroAndUnknownArgumentReturnsTwo() {
        assertEquals(0, RunWorkerMain.run(new String[]{"--help"}));
        assertEquals(0, RunWorkerMain.run(new String[]{"-h"}));
        assertEquals(2, RunWorkerMain.run(new String[]{"--bogus"}));
    }
}
