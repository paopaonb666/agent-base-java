package io.github.paopaonb666.agentbase.core.run;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RunIdsTest {

    @Test
    void newRunIdProducesUuidV7LowercaseAndUniqueValues() {
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < 100; i++) {
            String id = RunIds.newRunId();
            assertEquals(36, id.length());
            assertEquals(id.toLowerCase(), id);
            assertEquals('7', id.charAt(14));
            assertTrue("89ab".indexOf(id.charAt(19)) >= 0, id);
            assertTrue(ids.add(id));
        }
    }

    @Test
    void forkThreadIdUsesRandomTailAndPreservesShortIds() {
        String longId = "0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b";
        assertEquals("chat:fork-0c1d2e3f4a5b", RunIds.forkThreadId("chat", longId));
        assertEquals("chat:fork-123456789012", RunIds.forkThreadId("chat", "123456789012"));
        assertEquals("chat:fork-12345678901", RunIds.forkThreadId("chat", "12345678901"));
        assertEquals("chat:fork-", RunIds.forkThreadId("chat", null));
        assertEquals("chat:fork-", RunIds.forkThreadId("chat", ""));
    }
}
