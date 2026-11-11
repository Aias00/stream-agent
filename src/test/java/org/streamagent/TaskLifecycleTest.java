package org.streamagent.domain.access;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class TaskLifecycleTest {
    @Test
    void recoverableWaitingIsNotFailure() {
        for (String phase :
                new String[] {
                    "BLOCKED",
                    "RECOVERY_BLOCKED",
                    "RETRY_REQUIRED",
                    "WAITING_INPUT",
                    "WAITING_EVENT",
                    "WAITING_CAPACITY"
                }) {
            assertEquals("WAITING", TaskLifecycle.of(phase).get("state"));
            assertEquals(false, TaskLifecycle.of(phase).get("terminal"));
        }
    }

    @Test
    void executionCompletionAndWorkCompletionRemainDifferent() {
        assertEquals("ACTIVE", TaskLifecycle.of("WORKING").get("state"));
        assertEquals("COMPLETED", TaskLifecycle.of("ENDED").get("state"));
        assertEquals(true, TaskLifecycle.of("STOPPED").get("terminal"));
        assertEquals("FAILED", TaskLifecycle.of("EXPIRED").get("state"));
    }

    @Test
    void unknownStatesFailSafe() {
        assertEquals("UNKNOWN", TaskLifecycle.of("FUTURE_STATE").get("state"));
        assertEquals(false, TaskLifecycle.of(null).get("terminal"));
    }
}
