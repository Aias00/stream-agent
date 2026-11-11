package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.domain.access.*;
import org.streamagent.domain.model.ExecutionSelection;

import java.util.*;
import java.util.stream.Stream;

class ApiTaskIdempotencyTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void completedTaskCanBeReplayedAfterCapabilityIsDisabledUsingARotatedKey(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var first = f.key("alpha");
            var caller = f.access.authenticate(first.apiKey(), "tasks:create");
            String id = (String) f.tasks.submit(caller, "accepted", f.request()).get("id");
            String run =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?", String.class, id);
            f.base.store.complete(
                    f.base.store.claim(run, "worker", 60000), "{\"answer\":\"original\"}");
            var usage =
                    f.base.db.queryForList(
                            "SELECT * FROM agent_tenant_usage ORDER BY tenant_id,period_key");
            f.access.enableCapability("generate.text", "1", false, "admin");
            var rotated = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            f.access.revoke("alpha", first.credential().id(), "admin");
            var replay = f.tasks.submit(rotated, "accepted", f.request());
            assertEquals(id, replay.get("id"));
            assertEquals("COMPLETED", replay.get("status"));
            assertEquals(
                    "original",
                    ((JsonNode) f.tasks.result(rotated, id).get("data")).path("answer").asText());
            assertEquals(
                    1, f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            assertEquals(
                    usage,
                    f.base.db.queryForList(
                            "SELECT * FROM agent_tenant_usage ORDER BY tenant_id,period_key"));
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.tasks.submit(rotated, "new", f.request()))
                            .status);
            var changed =
                    new ApiTasks.Request(
                            "generate.text",
                            "1",
                            ApiPlatformTest.JSON.readTree("{\"unexpected\":true}"),
                            ApiPlatformTest.JSON.createObjectNode());
            assertEquals(
                    409,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.tasks.submit(rotated, "accepted", changed))
                            .status);
            assertEquals(
                    401,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.tasks.submit(caller, "accepted", f.request()))
                            .status);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void removedGrantDoesNotHideAcceptedTaskButCurrentCredentialAndApplicationChecksRemain(
            String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var c = f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            String id = (String) f.tasks.submit(caller, "accepted", f.request()).get("id");
            c =
                    f.access.save(
                            new ApiAccess.Client(
                                    c.id(),
                                    c.name(),
                                    c.environment(),
                                    true,
                                    c.revision(),
                                    Set.of(),
                                    c.scopes(),
                                    16,
                                    4,
                                    1000,
                                    1000000,
                                    120),
                            "admin");
            assertEquals(id, f.tasks.submit(caller, "accepted", f.request()).get("id"));
            assertEquals(
                    403,
                    assertThrows(ApiProblem.class, () -> f.tasks.submit(caller, "new", f.request()))
                            .status);
            var readKey =
                    f.access.issue(
                            c.id(),
                            new ApiAccess.KeyRequest(
                                    Set.of("tasks:read"), System.currentTimeMillis() + 3600000),
                            "admin");
            var readOnly = f.access.authenticate(readKey.apiKey(), "tasks:read");
            assertEquals(
                    403,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.tasks.submit(readOnly, "accepted", f.request()))
                            .status);
            f.access.save(
                    new ApiAccess.Client(
                            c.id(),
                            c.name(),
                            c.environment(),
                            false,
                            c.revision(),
                            c.grants(),
                            c.scopes(),
                            16,
                            4,
                            1000,
                            1000000,
                            120),
                    "admin");
            assertEquals(
                    401,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.tasks.submit(caller, "accepted", f.request()))
                            .status);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void disabledModelAndProfileOnlyBlockNewExecution(String backend) throws Exception {
        for (boolean disableModel : List.of(true, false))
            try (var f = new ApiPlatformTest.Fixture(backend)) {
                var model =
                        f.catalog.save(
                                new ExecutionSelection.ModelBinding(
                                        "model", 0, "Model", true, "default", "original"),
                                "admin");
                var profile =
                        f.catalog.save(
                                new ExecutionSelection.ExecutionProfile(
                                        "profile", 0, "Profile", true, 30, 20, 10, 8000, 128,
                                        10000),
                                "admin");
                var capability = f.access.definition("generate.text", "1", true).capability();
                f.access.register(
                        new ApiAccess.Capability(
                                capability.id(),
                                "2",
                                capability.agentId(),
                                capability.inputSchema(),
                                capability.resultSchema(),
                                120,
                                model.id(),
                                profile.id()),
                        "admin");
                var c = f.client("alpha");
                f.access.save(
                        new ApiAccess.Client(
                                c.id(),
                                c.name(),
                                c.environment(),
                                true,
                                c.revision(),
                                Set.of("generate.text@2"),
                                c.scopes(),
                                16,
                                4,
                                1000,
                                1000000,
                                120),
                        "admin");
                var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
                var request =
                        new ApiTasks.Request(
                                "generate.text",
                                "2",
                                f.request().input(),
                                f.request().businessReference());
                String id = (String) f.tasks.submit(caller, "accepted", request).get("id");
                if (disableModel)
                    f.catalog.save(
                            new ExecutionSelection.ModelBinding(
                                    model.id(),
                                    model.revision(),
                                    model.name(),
                                    false,
                                    model.route(),
                                    model.model()),
                            "admin");
                else
                    f.catalog.save(
                            new ExecutionSelection.ExecutionProfile(
                                    profile.id(),
                                    profile.revision(),
                                    profile.name(),
                                    false,
                                    30,
                                    20,
                                    10,
                                    8000,
                                    128,
                                    10000),
                            "admin");
                assertEquals(id, f.tasks.submit(caller, "accepted", request).get("id"));
                assertEquals(
                        403,
                        assertThrows(ApiProblem.class, () -> f.tasks.submit(caller, "new", request))
                                .status);
                assertEquals(
                        1,
                        f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void replayIsApplicationScopedAndStillBoundsInputBeforeCanonicalization(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            f.client("beta");
            var a = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var b = f.access.authenticate(f.key("beta").apiKey(), "tasks:create");
            String id = (String) f.tasks.submit(a, "same-key", f.request()).get("id");
            assertNotEquals(id, f.tasks.submit(b, "same-key", f.request()).get("id"));
            f.access.enableCapability("generate.text", "1", false, "admin");
            var deep = ApiPlatformTest.JSON.createObjectNode();
            var cursor = deep;
            for (int i = 0; i < 30; i++) cursor = cursor.putObject("child");
            var oversized = ApiPlatformTest.JSON.createObjectNode().put("text", "x".repeat(16001));
            for (var invalid : List.of(deep, oversized)) {
                var request =
                        new ApiTasks.Request(
                                "generate.text",
                                "1",
                                invalid,
                                ApiPlatformTest.JSON.createObjectNode());
                assertEquals(
                        422,
                        assertThrows(ApiProblem.class, () -> f.tasks.submit(a, "same-key", request))
                                .status);
            }
            assertEquals(
                    2, f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
        }
    }
}
