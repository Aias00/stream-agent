package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.domain.access.*;
import org.streamagent.domain.model.ExecutionSelection;
import org.streamagent.domain.model.ExecutionSelection.ExecutionProfile;

import java.util.*;
import java.util.stream.Stream;

class ExecutionProfileTimeoutTest {
    static final ObjectMapper JSON = new ObjectMapper();

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static ExecutionProfile legacyProfile() {
        return new ExecutionProfile(
                "timeouts", 0, "Timeouts", true, 120, 90, 30, 16000, 2048, 64000);
    }

    @Test
    void missingAndNullLegacyFieldsInheritIdleButExplicitInvalidValuesAreRejected()
            throws Exception {
        var old = legacyProfile();
        assertEquals(30, old.firstResponseSeconds());
        ObjectNode body = JSON.valueToTree(old);
        body.remove("firstResponseSeconds");
        assertEquals(30, JSON.treeToValue(body, ExecutionProfile.class).firstResponseSeconds());
        body.putNull("firstResponseSeconds");
        assertEquals(30, JSON.treeToValue(body, ExecutionProfile.class).firstResponseSeconds());
        for (int invalid : List.of(-1, 0, 91)) {
            body.put("firstResponseSeconds", invalid);
            assertThrows(
                    JsonMappingException.class,
                    () -> JSON.treeToValue(body, ExecutionProfile.class));
        }
        body.put("firstResponseSeconds", 60);
        body.put("idleSeconds", 5);
        var independent = JSON.treeToValue(body, ExecutionProfile.class);
        assertEquals(60, independent.firstResponseSeconds());
        assertEquals(5, independent.idleSeconds());
        body.put("generationSeconds", 30);
        assertThrows(
                JsonMappingException.class, () -> JSON.treeToValue(body, ExecutionProfile.class));
    }

    @Test
    void longerReasoningGenerationMustFitInsideTheTaskDeadline() {
        var profile =
                new ExecutionProfile(
                        "reasoning", 0, "Reasoning", true, 240, 180, 60, 60, 64000, 12000, 76000);
        assertEquals(180, profile.generationSeconds());
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new ExecutionProfile(
                                "bad", 0, "Bad", true, 120, 180, 60, 60, 64000, 12000, 76000));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new ExecutionProfile(
                                "bad", 0, "Bad", true, 300, 301, 60, 60, 64000, 12000, 76000));
    }

    @ParameterizedTest
    @MethodSource("databases")
    void catalogAndFrozenLegacyCapabilitiesRetainCompatibleIndependentTimeouts(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var profile = f.catalog.save(legacyProfile(), "admin");
            ObjectNode stored = JSON.valueToTree(profile);
            stored.remove("firstResponseSeconds");
            f.base.db.update(
                    "UPDATE agent_execution_catalog SET config_json=? WHERE kind='PROFILE' AND"
                            + " config_id=?",
                    stored.toString(),
                    profile.id());
            assertEquals(30, f.catalog.profile(profile.id()).firstResponseSeconds());
            var source = f.access.definition("generate.text", "1", true).capability();
            var definition =
                    f.access.register(
                            new ApiAccess.Capability(
                                    "timeouts.text",
                                    "1",
                                    "generate",
                                    source.inputSchema(),
                                    source.resultSchema(),
                                    120,
                                    null,
                                    profile.id()),
                            "admin");
            ObjectNode oldDefinition = JSON.valueToTree(definition);
            ((ObjectNode) oldDefinition.path("executionProfile")).remove("firstResponseSeconds");
            f.base.db.update(
                    "UPDATE agent_api_capability SET definition_json=? WHERE"
                            + " capability_id='timeouts.text' AND version='1'",
                    oldDefinition.toString());
            var client = f.client("alpha");
            f.access.save(
                    new ApiAccess.Client(
                            client.id(),
                            client.name(),
                            client.environment(),
                            true,
                            client.revision(),
                            Set.of("timeouts.text@1"),
                            client.scopes(),
                            client.maxPending(),
                            client.maxRunning(),
                            client.requestsPerMinute(),
                            client.dailyTokens(),
                            client.maxTaskSeconds()),
                    "admin");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var task =
                    f.tasks.submit(
                            caller,
                            "legacy-snapshot",
                            new ApiTasks.Request(
                                    "timeouts.text",
                                    "1",
                                    JSON.readTree("{\"text\":\"hello\"}"),
                                    JSON.createObjectNode()));
            // Reproduce an already queued pre-upgrade task, not just catalog JSON.
            f.base.db.update(
                    "UPDATE agent_api_task SET definition_json=? WHERE task_id=?",
                    oldDefinition.toString(),
                    task.get("id"));
            var changed =
                    f.catalog.save(
                            new ExecutionProfile(
                                    profile.id(),
                                    profile.revision(),
                                    profile.name(),
                                    true,
                                    120,
                                    90,
                                    60,
                                    5,
                                    16000,
                                    2048,
                                    64000),
                            "admin");
            assertEquals(60, changed.firstResponseSeconds());
            assertEquals(5, f.catalog.profile(profile.id()).idleSeconds());
            assertEquals(changed, f.catalog.profiles().getFirst());
            String session =
                    f.base.db.queryForObject(
                            "SELECT session_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task.get("id"));
            try (var ignored = f.agents.openForSession(session)) {
                assertEquals(30, ExecutionSelection.current().profile().firstResponseSeconds());
                assertEquals(30, ExecutionSelection.current().profile().idleSeconds());
            }
            assertEquals(
                    30,
                    f.access
                            .definition("timeouts.text", "1", true)
                            .executionProfile()
                            .firstResponseSeconds());
        }
    }
}
