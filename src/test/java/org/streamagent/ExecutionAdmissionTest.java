package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.access.*;

import java.util.*;

class ExecutionAdmissionTest {
    @Test
    void snapshotIsReadOnlyAndSharedQueueRefusalCarriesCapacity() throws Exception {
        try (var f = new ApiWorkflowsTest.Fixture()) {
            var admission = new ExecutionAdmission(f.base.db);
            var c = f.access.client("alpha");
            assertEquals(
                    0,
                    ((Number) ((Map<?, ?>) f.tasks.capacity(f.caller).get("tasks")).get("active"))
                            .intValue());
            assertEquals(0, f.count("agent_run"));
            for (int i = 0; i < 4; i++) f.tasks.submit(f.caller, "task-" + i, f.request());
            var snapshot = admission.snapshot(c);
            assertEquals(0, snapshot.get("dispatch_available"));
            assertEquals(4, admission.tasks(c).active());
            var limited =
                    new ApiAccess.Client(
                            c.id(),
                            c.name(),
                            c.environment(),
                            true,
                            c.revision(),
                            c.grants(),
                            c.scopes(),
                            4,
                            4,
                            c.requestsPerMinute(),
                            c.dailyTokens(),
                            c.maxTaskSeconds());
            var failure = assertThrows(ApiProblem.class, () -> admission.requireTasks(limited));
            assertEquals("QUEUE_LIMITED", failure.code);
            assertEquals(0, failure.capacity.get("available"));
            String id = f.submit(ApiWorkflowsTest.chain());
            assertEquals(1, admission.executions(c).active());
            assertEquals(4, admission.tasks(c).active());
            f.client("beta");
            var other = f.access.authenticate(f.key("beta").apiKey(), "tasks:create");
            assertEquals(0, ((Map<?, ?>) f.tasks.capacity(other).get("tasks")).get("active"));
        }
    }

    @Test
    void sharedFeedbackKeepsCodesAndDoesNotRetryStorageLimits() {
        var handler = new org.streamagent.gateway.api.ApiProblems();
        var capacity =
                handler.problem(
                        new ApiProblem(
                                429,
                                "QUEUE_LIMITED",
                                Map.of(
                                        "resource",
                                        "tasks",
                                        "active",
                                        4,
                                        "limit",
                                        4,
                                        "available",
                                        0)));
        assertEquals("1", capacity.getHeaders().getFirst("Retry-After"));
        assertEquals(true, capacity.getBody().get("retryable"));
        assertNotNull(capacity.getBody().get("capacity"));
        var storage = handler.problem(new ApiProblem(429, "WORK_STORAGE_LIMITED"));
        assertEquals(false, storage.getBody().get("retryable"));
        assertNull(storage.getHeaders().getFirst("Retry-After"));
    }
}
