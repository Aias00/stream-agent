package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.streamagent.domain.context.*;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.skills.WorkerSkills;
import org.streamagent.worker.tools.ToolRegistry;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;

@Tag("skill-policy")
class WorkerSkillsTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String GUIDANCE = "AUTHORIZED_GUIDANCE_MARKER";

    static Map<String, Object> definition() {
        return new LinkedHashMap<>(
                Map.of(
                        "id",
                        "workflow",
                        "revision",
                        2,
                        "name",
                        "Workflow",
                        "instructions",
                        GUIDANCE,
                        "enabled",
                        true,
                        "allowedAgents",
                        List.of("default"),
                        "requiredTools",
                        List.of("read_fixture"),
                        "requiredPermissions",
                        List.of("business:read")));
    }

    static Path catalog(List<?> skills) throws Exception {
        var path = Files.createTempFile("skill-catalog-", ".json");
        Files.writeString(path, JSON.writeValueAsString(Map.of("version", 1, "skills", skills)));
        return path;
    }

    static DurableStore.Run run(String session) {
        return new DurableStore.Run(
                UUID.randomUUID().toString(),
                session,
                "command",
                "RUNNING",
                "fixture",
                null,
                "",
                1,
                "worker",
                Long.MAX_VALUE);
    }

    static final class Fixture {
        final SessionSecurity security = mock(SessionSecurity.class);
        final ToolRegistry tools = mock(ToolRegistry.class);
        final AtomicReference<Set<String>> permissions =
                new AtomicReference<>(Set.of("skill:workflow", "business:read"));
        final AtomicReference<Map<String, ToolRegistry.Definition>> available =
                new AtomicReference<>(Map.of("read_fixture", mock(ToolRegistry.Definition.class)));

        Fixture() {
            when(security.enabled()).thenReturn(true);
            when(security.identity(anyString()))
                    .thenAnswer(
                            c ->
                                    new SessionSecurity.Identity(
                                            "tenant-a",
                                            "alice",
                                            permissions.get(),
                                            Map.of(),
                                            System.currentTimeMillis() + 60000));
            when(tools.snapshot(anyString())).thenAnswer(c -> available.get());
        }

        WorkerSkills service(List<?> definitions, int limit) throws Exception {
            return new WorkerSkills(catalog(definitions).toString(), limit, security, tools, JSON);
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"skill-permission", "extra-permission", "dependency", "agent", "disabled"})
    void filtersUnauthorizedGuidanceBeforeExposure(String missing) throws Exception {
        var f = new Fixture();
        var def = definition();
        switch (missing) {
            case "skill-permission" -> f.permissions.set(Set.of("business:read"));
            case "extra-permission" -> f.permissions.set(Set.of("skill:workflow"));
            case "dependency" -> f.available.set(Map.of());
            case "agent" -> def.put("allowedAgents", List.of("other-agent"));
            case "disabled" -> def.put("enabled", false);
        }
        var service = f.service(List.of(def), 4000);
        try (var ignored = service.open(run("session"))) {
            assertTrue(service.messages("session").isEmpty());
            assertTrue(service.provenance("session").isEmpty());
        }
    }

    @Test
    void exposesOnlyAuthorizedGuidanceAndHashesItsProvenance() throws Exception {
        var f = new Fixture();
        var service = f.service(List.of(definition()), 4000);
        try (var ignored = service.open(run("session"))) {
            assertTrue(service.messages("session").getFirst().content().contains(GUIDANCE));
            var audit = service.provenance("session").getFirst();
            assertEquals("workflow", audit.id());
            assertEquals(2, audit.revision());
            assertEquals(TextTerms.hash(GUIDANCE), audit.sha256());
            assertFalse(JSON.writeValueAsString(audit).contains(GUIDANCE));
            assertThrows(CancellationException.class, () -> service.messages("another-session"));
        }
        assertTrue(service.messages("session").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"permission", "dependency"})
    void revocationStopsUseOfAlreadySelectedGuidance(String change) throws Exception {
        var f = new Fixture();
        var service = f.service(List.of(definition()), 4000);
        try (var ignored = service.open(run("session"))) {
            if (change.equals("permission")) f.permissions.set(Set.of());
            else f.available.set(Map.of());
            assertThrows(CancellationException.class, () -> service.checkActive("session"));
            assertThrows(CancellationException.class, () -> service.messages("session"));
        }
    }

    @Test
    void newGrantsCannotAddGuidanceMidRunAndRepeatedCloseCannotClearAnotherRun() throws Exception {
        var f = new Fixture();
        f.permissions.set(Set.of());
        var service = f.service(List.of(definition()), 4000);
        var old = service.open(run("session"));
        f.permissions.set(Set.of("skill:workflow", "business:read"));
        assertTrue(service.messages("session").isEmpty());
        old.close();
        try (var current = service.open(run("session"))) {
            old.close();
            assertEquals(1, service.messages("session").size());
        }
    }

    @Test
    void selectionBudgetIsEnforcedWithoutLeakingAScope() throws Exception {
        var f = new Fixture();
        var def = definition();
        def.put("instructions", "x".repeat(400));
        var service = f.service(List.of(def), 256);
        assertThrows(ContextBudget.Exceeded.class, () -> service.open(run("session")));
        assertTrue(service.messages("session").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "version",
                "duplicate",
                "unknown-field",
                "bad-agent",
                "bad-permission",
                "oversize-text",
                "oversize-file",
                "trailing",
                "duplicate-field"
            })
    void rejectsMalformedCatalogsAtStartup(String invalid) throws Exception {
        var f = new Fixture();
        var def = definition();
        String text;
        switch (invalid) {
            case "version" ->
                    text = JSON.writeValueAsString(Map.of("version", 2, "skills", List.of(def)));
            case "duplicate" ->
                    text =
                            JSON.writeValueAsString(
                                    Map.of("version", 1, "skills", List.of(def, def)));
            case "unknown-field" -> {
                def.put("grantTools", true);
                text = JSON.writeValueAsString(Map.of("version", 1, "skills", List.of(def)));
            }
            case "bad-agent" -> {
                def.put("allowedAgents", List.of("*"));
                text = JSON.writeValueAsString(Map.of("version", 1, "skills", List.of(def)));
            }
            case "bad-permission" -> {
                def.put("requiredPermissions", List.of("invalid permission"));
                text = JSON.writeValueAsString(Map.of("version", 1, "skills", List.of(def)));
            }
            case "oversize-text" -> {
                def.put("instructions", "x".repeat(4001));
                text = JSON.writeValueAsString(Map.of("version", 1, "skills", List.of(def)));
            }
            case "oversize-file" -> text = " ".repeat(131073);
            case "trailing" ->
                    text =
                            JSON.writeValueAsString(Map.of("version", 1, "skills", List.of(def)))
                                    + " {}";
            default -> text = "{\"version\":1,\"version\":1,\"skills\":[]}";
        }
        var path = Files.createTempFile("invalid-skill-", ".json");
        Files.writeString(path, text);
        assertThrows(
                IllegalArgumentException.class,
                () -> new WorkerSkills(path.toString(), 4000, f.security, f.tools, JSON));
    }

    @ParameterizedTest
    @ValueSource(ints = {9, 33})
    void catalogAndPerRunSelectionCountsAreBounded(int count) throws Exception {
        var f = new Fixture();
        var definitions = new ArrayList<Map<String, Object>>();
        var scopes = new HashSet<String>();
        scopes.add("business:read");
        for (int i = 0; i < count; i++) {
            var def = definition();
            def.put("id", "workflow-" + i);
            definitions.add(def);
            scopes.add("skill:workflow-" + i);
        }
        f.permissions.set(Set.copyOf(scopes));
        if (count > 32)
            assertThrows(IllegalArgumentException.class, () -> f.service(definitions, 16000));
        else {
            var service = f.service(definitions, 16000);
            assertThrows(IllegalStateException.class, () -> service.open(run("session")));
            assertTrue(service.messages("session").isEmpty());
        }
    }

    @Test
    void gatewayAndRuntimeDoNotLoadSkillFilesOrCreateWorkerDependencies() {
        for (String role : List.of("gateway", "runtime"))
            new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                    .withUserConfiguration(WorkerSkills.class)
                    .withPropertyValues(
                            "agent.deployment.role=" + role,
                            "agent.skills.config=/nonexistent/skill.json")
                    .run(
                            context -> {
                                assertNull(context.getStartupFailure());
                                assertTrue(context.getBeansOfType(Skills.class).isEmpty());
                            });
    }

    @Test
    void catalogIsOptInAndRequiresAuthentication() throws Exception {
        var f = new Fixture();
        when(f.security.enabled()).thenReturn(false);
        var empty = new WorkerSkills("", 4000, f.security, f.tools, JSON);
        try (var ignored = empty.open(run("s"))) {
            assertTrue(empty.messages("s").isEmpty());
        }
        var path = catalog(List.of(definition()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new WorkerSkills(path.toString(), 4000, f.security, f.tools, JSON));
    }
}
