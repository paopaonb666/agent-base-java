package io.github.paopaonb666.agentbase.memory.pipeline;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class StructuredExtractorTest {

    @Test
    void parsesValidCandidatesAndNormalizes() {
        var list = StructuredExtractor.parse(
                "\u0060\u0060\u0060json\n[{\"content\":\"喜欢咖啡\",\"kind\":\"semantic\",\"salience\":2,\"tags\":[\"food\"]}]\n\u0060\u0060\u0060");
        assertEquals(1, list.size());
        assertEquals("喜欢咖啡", list.get(0).content());
        assertEquals(1.0, list.get(0).salience());
        assertEquals(List.of("food"), list.get(0).tags());
    }

    @Test
    void retriesThenSucceeds() {
        AtomicInteger calls = new AtomicInteger();
        var list = StructuredExtractor.extract("用户：喜欢咖啡", () -> {
            if (calls.incrementAndGet() < 3) return "not json";
            return "[{\"content\":\"喜欢咖啡\",\"kind\":\"semantic\",\"salience\":0.8}]";
        }, 3, "none");
        assertEquals(1, list.size());
        assertEquals(3, calls.get());
    }

    @Test
    void fallsBackHeuristicallyOrThrows() {
        var list = StructuredExtractor.extract("用户：喜欢咖啡\n其他内容", () -> "bad", 2, "heuristic");
        assertEquals(1, list.size());
        assertTrue(list.get(0).content().contains("喜欢咖啡"));
        assertThrows(IllegalArgumentException.class,
                () -> StructuredExtractor.extract("x", () -> "bad", 2, "none"));
    }
}
