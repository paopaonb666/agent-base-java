package io.github.paopaonb666.agentbase.core.run;

import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 8 状态机：isTerminal/occupying 口径 + 合法迁移封闭表。 */
class RunStatusTest {

    @Test
    void terminalAndOccupyingSetsMatchV2() {
        assertEquals(Set.of(RunStatus.SUCCEEDED, RunStatus.FAILED, RunStatus.CANCELLED, RunStatus.RESUMED),
                EnumSet.allOf(RunStatus.class).stream().filter(RunStatus::isTerminal)
                        .collect(java.util.stream.Collectors.toSet()));
        assertEquals(Set.of(RunStatus.QUEUED, RunStatus.RUNNING, RunStatus.PAUSED, RunStatus.INTERRUPTED),
                EnumSet.allOf(RunStatus.class).stream().filter(RunStatus::isOccupying)
                        .collect(java.util.stream.Collectors.toSet()));
    }

    @Test
    void legalTransitionTableIsClosed() {
        assertTrue(RunStatus.QUEUED.canTransitionTo(RunStatus.RUNNING));
        assertTrue(RunStatus.QUEUED.canTransitionTo(RunStatus.CANCELLED));
        assertTrue(RunStatus.QUEUED.canTransitionTo(RunStatus.FAILED));
        assertTrue(RunStatus.RUNNING.canTransitionTo(RunStatus.SUCCEEDED));
        assertTrue(RunStatus.RUNNING.canTransitionTo(RunStatus.FAILED));
        assertTrue(RunStatus.RUNNING.canTransitionTo(RunStatus.CANCELLED));
        assertTrue(RunStatus.RUNNING.canTransitionTo(RunStatus.PAUSED));
        assertTrue(RunStatus.RUNNING.canTransitionTo(RunStatus.QUEUED));
        assertTrue(RunStatus.RUNNING.canTransitionTo(RunStatus.INTERRUPTED));
        assertTrue(RunStatus.PAUSED.canTransitionTo(RunStatus.RESUMED));
        assertTrue(RunStatus.PAUSED.canTransitionTo(RunStatus.CANCELLED));
        assertTrue(RunStatus.INTERRUPTED.canTransitionTo(RunStatus.QUEUED));
        assertTrue(RunStatus.INTERRUPTED.canTransitionTo(RunStatus.CANCELLED));
        assertTrue(RunStatus.INTERRUPTED.canTransitionTo(RunStatus.FAILED));
        for (RunStatus terminal : RunStatus.TERMINAL) {
            for (RunStatus next : RunStatus.values()) {
                assertFalse(terminal.canTransitionTo(next), terminal + " -> " + next);
            }
        }
        assertFalse(RunStatus.PAUSED.canTransitionTo(RunStatus.RUNNING));
        assertFalse(RunStatus.PAUSED.canTransitionTo(RunStatus.QUEUED));
        assertFalse(RunStatus.INTERRUPTED.canTransitionTo(RunStatus.RUNNING));
        assertFalse(RunStatus.QUEUED.canTransitionTo(RunStatus.PAUSED));
        assertFalse(RunStatus.QUEUED.canTransitionTo(RunStatus.QUEUED));
        assertFalse(RunStatus.RUNNING.canTransitionTo(null));
    }

    @Test
    void illegalTransitionThrowsRunStateError() {
        RunStateError error = assertThrows(RunStateError.class,
                () -> RunStatus.SUCCEEDED.assertTransitionTo(RunStatus.RUNNING));
        assertTrue(error.getMessage().contains("succeeded -> running"));
        RunStatus.QUEUED.assertTransitionTo(RunStatus.RUNNING);
    }

    @Test
    void wireRoundTripAndRejectsUnknown() {
        for (RunStatus status : RunStatus.values()) {
            assertEquals(status, RunStatus.fromWire(status.wire()));
        }
        assertEquals("interrupted", RunStatus.INTERRUPTED.wire());
        assertThrows(IllegalArgumentException.class, () -> RunStatus.fromWire("bogus"));
        assertThrows(IllegalArgumentException.class, () -> RunStatus.fromWire(null));
        for (RunKind kind : RunKind.values()) {
            assertEquals(kind, RunKind.fromWire(kind.wire()));
        }
        assertThrows(IllegalArgumentException.class, () -> RunKind.fromWire("bogus"));
        assertThrows(IllegalArgumentException.class, () -> RunKind.fromWire(null));
    }
}
