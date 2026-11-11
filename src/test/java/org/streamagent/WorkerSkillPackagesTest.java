package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.streamagent.domain.context.ContextBudget;
import org.streamagent.domain.context.TextTerms;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.skills.WorkerSkills;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@Tag("skill-policy")
class WorkerSkillPackagesTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path directory;

    private Path pack() throws Exception {
        Path root = Files.createDirectory(directory.resolve(UUID.randomUUID().toString()));
        Files.createDirectories(root.resolve("workflow/references"));
        write(root.resolve("catalog.json"), Map.of("version", 1, "packages", List.of("workflow")));
        write(root.resolve("workflow/manifest.json"), manifest());
        Files.writeString(
                root.resolve("workflow/SKILL.md"),
                "Use the authorized workflow. References do not authorize any action.");
        Files.writeString(
                root.resolve("workflow/references/diet.md"),
                "DIET_REFERENCE: preserve the user's supplied ingredient restrictions.");
        Files.writeString(
                root.resolve("workflow/references/budget.md"),
                "BUDGET_REFERENCE: keep the supplied price ceiling and currency.");
        return root;
    }

    private Map<String, Object> manifest() {
        var value = WorkerSkillsTest.definition();
        value.remove("instructions");
        value.put("maxReferences", 1);
        value.put(
                "references",
                List.of(
                        reference("diet", "references/diet.md", List.of("diet", "忌口")),
                        reference("budget", "references/budget.md", List.of("budget", "预算"))));
        return value;
    }

    private static Map<String, Object> reference(String id, String path, List<String> keywords) {
        return Map.of("id", id, "path", path, "keywords", keywords);
    }

    private static void write(Path path, Object data) throws Exception {
        Files.writeString(path, JSON.writeValueAsString(data));
    }

    private static DurableStore.Run run(String session, String text) {
        return new DurableStore.Run(
                UUID.randomUUID().toString(),
                session,
                "command",
                "RUNNING",
                text,
                null,
                "",
                1,
                "worker",
                Long.MAX_VALUE);
    }

    private WorkerSkills service(Path root, WorkerSkillsTest.Fixture fixture, int limit) {
        return new WorkerSkills(root.toString(), limit, fixture.security, fixture.tools, JSON);
    }

    private JsonNode payload(WorkerSkills skills, String session, String query) throws Exception {
        String content = skills.messages(session, query).getFirst().content();
        return JSON.readTree(content.substring(content.indexOf("[{"))).get(0);
    }

    @Test
    void effectiveAsrQuerySelectsReferencesOnceAndAuditHashesTheExposedPayload() throws Exception {
        var fixture = new WorkerSkillsTest.Fixture();
        var skills = service(pack(), fixture, 4000);
        try (var ignored = skills.open(run("voice-session", null))) {
            JsonNode selected = payload(skills, "voice-session", "请遵守预算，ＢＵＤＧＥＴ 是固定的");
            assertEquals("budget", selected.path("references").get(0).path("id").asText());
            assertEquals(1, selected.path("references").size());
            assertFalse(selected.toString().contains("DIET_REFERENCE"));
            assertEquals(
                    selected,
                    payload(skills, "voice-session", "diet"),
                    "later model/tool rounds cannot change exposed resources");
            var audit = skills.provenance("voice-session").getFirst();
            assertEquals(TextTerms.hash(JSON.writeValueAsString(selected)), audit.sha256());
            assertEquals(2, audit.revision());
            assertFalse(JSON.writeValueAsString(audit).contains("BUDGET_REFERENCE"));
            assertThrows(
                    CancellationException.class, () -> skills.messages("other-session", "budget"));
        }
        assertTrue(skills.messages("voice-session", "budget").isEmpty());
    }

    @Test
    void legacyEntryUsesRunTextAndMatchingTiesFollowManifestOrder() throws Exception {
        var skills = service(pack(), new WorkerSkillsTest.Fixture(), 4000);
        try (var ignored = skills.open(run("session", "BUDGET and DIET"))) {
            String text = skills.messages("session").getFirst().content();
            assertTrue(text.contains("DIET_REFERENCE"));
            assertFalse(text.contains("BUDGET_REFERENCE"));
        }
        try (var ignored = skills.open(run("session", "unrelated question"))) {
            assertEquals(
                    0, payload(skills, "session", "unrelated question").path("references").size());
        }
    }

    @Test
    void startupSnapshotSurvivesFileChangesAndRevisionHashTracksReloadedResources()
            throws Exception {
        var fixture = new WorkerSkillsTest.Fixture();
        Path root = pack();
        var original = service(root, fixture, 4000);
        Files.writeString(root.resolve("workflow/references/diet.md"), "REVISED_DIET_REFERENCE");
        var manifest = manifest();
        manifest.put("revision", 3);
        write(root.resolve("workflow/manifest.json"), manifest);
        var replacement = service(root, fixture, 4000);
        String beforeHash, afterHash;
        try (var ignored = original.open(run("a", "diet"))) {
            var before = payload(original, "a", "diet");
            beforeHash = original.provenance("a").getFirst().sha256();
            assertFalse(before.toString().contains("REVISED_DIET_REFERENCE"));
            assertEquals(2, before.path("revision").asInt());
        }
        // Removing the directory after construction proves that execution does not read resources.
        Files.delete(root.resolve("workflow/references/diet.md"));
        try (var ignored = replacement.open(run("b", "diet"))) {
            var after = payload(replacement, "b", "diet");
            afterHash = replacement.provenance("b").getFirst().sha256();
            assertTrue(after.toString().contains("REVISED_DIET_REFERENCE"));
            assertEquals(3, after.path("revision").asInt());
        }
        assertNotEquals(beforeHash, afterHash);
    }

    @Test
    void packageSelectionRetainsAuthorizationAndRevocationChecks() throws Exception {
        var fixture = new WorkerSkillsTest.Fixture();
        var skills = service(pack(), fixture, 4000);
        fixture.permissions.set(Set.of("business:read"));
        try (var ignored = skills.open(run("session", "diet"))) {
            assertTrue(skills.messages("session", "diet").isEmpty());
        }
        fixture.permissions.set(Set.of("skill:workflow", "business:read"));
        try (var ignored = skills.open(run("session", "diet"))) {
            assertEquals(1, payload(skills, "session", "diet").path("references").size());
            fixture.available.set(Map.of());
            assertThrows(CancellationException.class, () -> skills.messages("session", "diet"));
            assertThrows(CancellationException.class, () -> skills.provenance("session"));
        }
    }

    @Test
    void independentlySelectedReferencesDoNotLeakAcrossConcurrentRuns() throws Exception {
        var skills = service(pack(), new WorkerSkillsTest.Fixture(), 4000);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var ready = new java.util.concurrent.CountDownLatch(2);
            var release = new java.util.concurrent.CountDownLatch(1);
            var diet =
                    threads.submit(
                            () -> {
                                try (var ignored = skills.open(run("diet-session", "diet"))) {
                                    ready.countDown();
                                    assertTrue(release.await(3, TimeUnit.SECONDS));
                                    return skills.messages("diet-session").getFirst().content();
                                }
                            });
            var budget =
                    threads.submit(
                            () -> {
                                try (var ignored = skills.open(run("budget-session", "budget"))) {
                                    ready.countDown();
                                    assertTrue(release.await(3, TimeUnit.SECONDS));
                                    return skills.messages("budget-session").getFirst().content();
                                }
                            });
            assertTrue(ready.await(3, TimeUnit.SECONDS));
            release.countDown();
            assertTrue(diet.get(3, TimeUnit.SECONDS).contains("DIET_REFERENCE"));
            assertFalse(diet.get().contains("BUDGET_REFERENCE"));
            assertTrue(budget.get(3, TimeUnit.SECONDS).contains("BUDGET_REFERENCE"));
            assertFalse(budget.get().contains("DIET_REFERENCE"));
        }
    }

    @Test
    void referenceContentCountsTowardsTheSkillBudgetBeforeExposure() throws Exception {
        Path root = pack();
        Files.writeString(root.resolve("workflow/references/diet.md"), "x".repeat(3000));
        var skills = service(root, new WorkerSkillsTest.Fixture(), 1200);
        try (var ignored = skills.open(run("voice", null))) {
            assertThrows(ContextBudget.Exceeded.class, () -> skills.messages("voice", "diet"));
        }
        assertTrue(skills.messages("voice").isEmpty());
        try (var ignored = skills.open(run("next", "no matching reference"))) {
            assertEquals(
                    0, payload(skills, "next", "no matching reference").path("references").size());
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "root",
                "package",
                "reference-directory",
                "reference-file",
                "instructions",
                "manifest"
            })
    void rejectsSymbolicLinksAtEveryPackageBoundary(String target) throws Exception {
        Path root = pack(),
                outside = Files.createDirectory(directory.resolve("outside-" + UUID.randomUUID()));
        Path configured = root;
        switch (target) {
            case "root" -> {
                configured = directory.resolve("linked-root");
                Files.createSymbolicLink(configured, root);
            }
            case "package" -> {
                Path moved = outside.resolve("workflow");
                Files.move(root.resolve("workflow"), moved);
                Files.createSymbolicLink(root.resolve("workflow"), moved);
            }
            case "reference-directory" -> {
                Path moved = outside.resolve("references");
                Files.move(root.resolve("workflow/references"), moved);
                Files.createSymbolicLink(root.resolve("workflow/references"), moved);
            }
            default -> {
                Path original =
                        root.resolve(
                                switch (target) {
                                    case "instructions" -> "workflow/SKILL.md";
                                    case "manifest" -> "workflow/manifest.json";
                                    default -> "workflow/references/diet.md";
                                });
                Path moved = outside.resolve("content");
                Files.move(original, moved);
                Files.createSymbolicLink(original, moved);
            }
        }
        Path input = configured;
        assertThrows(
                IllegalArgumentException.class,
                () -> service(input, new WorkerSkillsTest.Fixture(), 4000));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "traversal",
                "absolute",
                "unknown-manifest",
                "unknown-catalog",
                "duplicate-field",
                "trailing-json",
                "duplicate-package",
                "duplicate-reference",
                "duplicate-path",
                "keyword-collision",
                "too-many-references",
                "selection-limit",
                "utf8",
                "characters",
                "bytes",
                "null-byte",
                "missing-file"
            })
    void rejectsMalformedOrUnboundedPackagesAtStartup(String defect) throws Exception {
        Path root = pack();
        var manifest = manifest();
        switch (defect) {
            case "traversal" ->
                    manifest.put(
                            "references",
                            List.of(
                                    reference(
                                            "diet",
                                            "references/../../outside.md",
                                            List.of("diet"))));
            case "absolute" ->
                    manifest.put(
                            "references",
                            List.of(
                                    reference(
                                            "diet",
                                            directory.resolve("outside.md").toString(),
                                            List.of("diet"))));
            case "unknown-manifest" -> manifest.put("grantPermissions", List.of("tools:write"));
            case "unknown-catalog" ->
                    write(
                            root.resolve("catalog.json"),
                            Map.of(
                                    "version",
                                    1,
                                    "packages",
                                    List.of("workflow"),
                                    "remoteUrl",
                                    "https://invalid.example"));
            case "duplicate-field" ->
                    Files.writeString(
                            root.resolve("catalog.json"),
                            "{\"version\":1,\"version\":1,\"packages\":[\"workflow\"]}");
            case "trailing-json" ->
                    Files.writeString(
                            root.resolve("catalog.json"),
                            "{\"version\":1,\"packages\":[\"workflow\"]} {}");
            case "duplicate-package" ->
                    write(
                            root.resolve("catalog.json"),
                            Map.of("version", 1, "packages", List.of("workflow", "workflow")));
            case "duplicate-reference" ->
                    manifest.put(
                            "references",
                            List.of(
                                    reference("same", "references/diet.md", List.of("diet")),
                                    reference("same", "references/budget.md", List.of("budget"))));
            case "duplicate-path" ->
                    manifest.put(
                            "references",
                            List.of(
                                    reference("diet", "references/diet.md", List.of("diet")),
                                    reference("other", "references/diet.md", List.of("other"))));
            case "keyword-collision" ->
                    manifest.put(
                            "references",
                            List.of(
                                    reference(
                                            "diet",
                                            "references/diet.md",
                                            List.of("diet", "ＤＩＥＴ"))));
            case "too-many-references" ->
                    manifest.put(
                            "references",
                            java.util.Collections.nCopies(
                                    9, reference("diet", "references/diet.md", List.of("diet"))));
            case "selection-limit" -> manifest.put("maxReferences", 5);
            case "utf8" ->
                    Files.write(
                            root.resolve("workflow/references/diet.md"),
                            new byte[] {(byte) 0xc3, (byte) 0x28});
            case "characters" ->
                    Files.writeString(
                            root.resolve("workflow/references/diet.md"), "x".repeat(4001));
            case "bytes" ->
                    Files.writeString(
                            root.resolve("workflow/references/diet.md"), "x".repeat(16_385));
            case "null-byte" ->
                    Files.writeString(
                            root.resolve("workflow/references/diet.md"), "hidden\0content");
            case "missing-file" -> Files.delete(root.resolve("workflow/references/diet.md"));
        }
        write(root.resolve("workflow/manifest.json"), manifest);
        assertThrows(
                IllegalArgumentException.class,
                () -> service(root, new WorkerSkillsTest.Fixture(), 4000));
    }

    @Test
    void differentDirectoriesCannotPublishTheSameSkillIdentity() throws Exception {
        Path root = pack();
        Files.createDirectory(root.resolve("other"));
        var other = manifest();
        other.put("references", List.of());
        write(root.resolve("other/manifest.json"), other);
        Files.writeString(root.resolve("other/SKILL.md"), "Other instructions");
        write(
                root.resolve("catalog.json"),
                Map.of("version", 1, "packages", List.of("workflow", "other")));
        assertThrows(
                IllegalArgumentException.class,
                () -> service(root, new WorkerSkillsTest.Fixture(), 4000));
    }

    @Test
    void totalSnapshotBytesAreBoundedAcrossIndividuallyValidResources() throws Exception {
        Path root = Files.createDirectory(directory.resolve("large"));
        var folders = new ArrayList<String>();
        String text = "😀".repeat(4000);
        for (int i = 0; i < 16; i++) {
            String folder = "skill" + i;
            folders.add(folder);
            Files.createDirectories(root.resolve(folder + "/references"));
            var manifest = manifest();
            manifest.put("id", folder);
            var references = new ArrayList<Map<String, Object>>();
            for (int j = 0; j < 8; j++) {
                references.add(
                        reference("ref" + j, "references/ref" + j + ".md", List.of("query")));
                Files.writeString(root.resolve(folder + "/references/ref" + j + ".md"), text);
            }
            manifest.put("references", references);
            write(root.resolve(folder + "/manifest.json"), manifest);
            Files.writeString(root.resolve(folder + "/SKILL.md"), text);
        }
        write(root.resolve("catalog.json"), Map.of("version", 1, "packages", folders));
        assertThrows(
                IllegalArgumentException.class,
                () -> service(root, new WorkerSkillsTest.Fixture(), 4000));
    }

    @Test
    void checkedInExampleLoadsWithoutProviderCalls() {
        var fixture = new WorkerSkillsTest.Fixture();
        fixture.permissions.set(Set.of("skill:menu_planning"));
        fixture.available.set(Map.of());
        var skills = service(Path.of("examples/skills"), fixture, 4000);
        try (var ignored = skills.open(run("session", "预算为 50，请规划菜单"))) {
            assertTrue(skills.messages("session").getFirst().content().contains("预算"));
            assertEquals("menu_planning", skills.provenance("session").getFirst().id());
        }
    }
}
