package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.resources.*;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.resources.GitResourceProvider;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

class ResourceSnapshotsTest {
    @Test
    void unicodeDiffPagesRespectUtf8BudgetWithoutLosingEvidence() throws Exception {
        var cache = cache();
        Path work = temporary.resolve("unicode-work");
        git(cache.path(), "worktree", "add", "--detach", work.toString(), cache.after());
        Files.writeString(work.resolve("sample.txt"), "汉".repeat(18000) + "\n");
        git(work, "add", "sample.txt");
        git(work, "commit", "-m", "unicode");
        String head = git(work, "rev-parse", "HEAD");
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var service = service(f, env(cache));
            var base =
                    ref(
                            service.create(
                                    caller,
                                    "unicode-base",
                                    new ResourceSnapshots.Request(
                                            "code", cache.after(), List.of("sample.txt"))));
            var target =
                    ref(
                            service.create(
                                    caller,
                                    "unicode-head",
                                    new ResourceSnapshots.Request(
                                            "code", head, List.of("sample.txt"))));
            String task =
                    (String)
                            f.tasks
                                    .submit(
                                            caller,
                                            "unicode-diff",
                                            ContextResourcesTest.request(f, base, target))
                                    .get("id");
            var run = ContextResourcesTest.run(f, task);
            int offset = 0;
            var combined = new StringBuilder();
            while (true) {
                var page =
                        service.diff(
                                run,
                                base.resource_id(),
                                target.resource_id(),
                                "sample.txt",
                                offset,
                                () -> {});
                assertTrue(ApiPlatformTest.JSON.writeValueAsBytes(page).length <= 15000);
                combined.append(page.get("text"));
                int next = ((Number) page.get("next_offset")).intValue();
                assertTrue(next > offset);
                if (!Boolean.TRUE.equals(page.get("has_more"))) break;
                offset = next;
            }
            assertTrue(combined.toString().contains("汉".repeat(18000)));
        }
    }

    @TempDir Path temporary;

    String git(Path path, String... args) throws Exception {
        var command =
                new ArrayList<String>(
                        List.of(
                                "/usr/bin/git",
                                "-c",
                                "core.hooksPath=/dev/null",
                                "-c",
                                "user.name=fixture",
                                "-c",
                                "user.email=fixture@example.invalid",
                                "-c",
                                "commit.gpgsign=false",
                                "-C",
                                path.toString()));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String result =
                new String(
                        process.getInputStream().readAllBytes(),
                        java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), result);
        return result.strip();
    }

    record Cache(Path path, String before, String after) {}

    Cache cache() throws Exception {
        Path repo = temporary.resolve(UUID.randomUUID().toString());
        Files.createDirectory(repo);
        git(repo, "init");
        Files.writeString(repo.resolve("sample.txt"), "first version\nneedle before\n");
        Files.createSymbolicLink(repo.resolve("outside"), Path.of("/etc/passwd"));
        Files.write(repo.resolve("binary"), new byte[] {0, 1, 2});
        git(repo, "add", ".");
        git(repo, "commit", "-m", "first");
        String before = git(repo, "rev-parse", "HEAD");
        Files.writeString(repo.resolve("sample.txt"), "second version\nneedle after\n");
        git(repo, "add", ".");
        git(repo, "commit", "-m", "second");
        String after = git(repo, "rev-parse", "HEAD");
        Path cache = temporary.resolve(UUID.randomUUID() + ".git");
        git(repo, "clone", "--bare", repo.toString(), cache.toString());
        return new Cache(cache, before, after);
    }

    MockEnvironment env(Cache cache) {
        return new MockEnvironment()
                .withProperty("agent.resources.enabled", "true")
                .withProperty("agent.resources.sources.code.enabled", "true")
                .withProperty("agent.resources.sources.code.kind", "git")
                .withProperty("agent.resources.sources.code.location", cache.path().toString())
                .withProperty("agent.resources.sources.code.client-id", "alpha");
    }

    ResourceSnapshots service(ApiPlatformTest.Fixture f, MockEnvironment env) {
        var contexts = ContextResourcesTest.resources(f);
        var result =
                new ResourceSnapshots(
                        contexts,
                        f.access,
                        f.base.db,
                        (TenantGovernance) ReflectionTestUtils.getField(f.tasks, "governance"),
                        env,
                        List.of(new GitResourceProvider()));
        var beans = new StaticListableBeanFactory();
        beans.addBean("snapshots", result);
        ReflectionTestUtils.setField(
                contexts, "versionedResources", beans.getBeanProvider(ResourceSnapshots.class));
        return result;
    }

    ContextResources.Ref ref(Map<String, Object> response) {
        return ApiPlatformTest.JSON.convertValue(
                response.get("context_ref"), ContextResources.Ref.class);
    }

    @Test
    void plainContextDoesNotMakeAnUnattachedVersionedSnapshotAvailable() throws Exception {
        var cache = cache();
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var contexts = ContextResourcesTest.resources(f);
            var inline = ContextResourcesTest.ref(contexts.upload(caller, "inline",
                    new ContextResources.Upload("evidence", "text/plain", "inline only")));
            var snapshots = service(f, env(cache));
            var other = ref(snapshots.create(caller, "other",
                    new ResourceSnapshots.Request("code", cache.before(), List.of())));
            String task = (String) f.tasks.submit(caller, "inline-task",
                    ContextResourcesTest.request(f, inline)).get("id");
            var run = ContextResourcesTest.run(f, task);
            assertFalse(snapshots.hasBoundSnapshot(run));
            String id = inline.resource_id();
            assertEquals("RESOURCE_SNAPSHOT_NOT_FOUND", assertThrows(ApiProblem.class,
                    () -> snapshots.list(run, id, 0, () -> {})).code);
            assertEquals("RESOURCE_SNAPSHOT_NOT_FOUND", assertThrows(ApiProblem.class,
                    () -> snapshots.search(run, id, "needle", () -> {})).code);
            assertEquals("RESOURCE_SNAPSHOT_NOT_FOUND", assertThrows(ApiProblem.class,
                    () -> snapshots.read(run, id, "sample.txt", 1, () -> {})).code);
            assertEquals("RESOURCE_SNAPSHOT_NOT_BOUND", assertThrows(ApiProblem.class,
                    () -> snapshots.list(run, other.resource_id(), 0, () -> {})).code);
        }
    }

    @Test
    void twoTasksShareObjectsButReadOnlyTheirFrozenVersionAndAuthorizedBinding() throws Exception {
        var cache = cache();
        try (var f = new ApiPlatformTest.Fixture("h2");
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var snapshots = service(f, env(cache));
            var a =
                    ref(
                            snapshots.create(
                                    caller,
                                    "a",
                                    new ResourceSnapshots.Request(
                                            "code", cache.before(), List.of("sample.txt"))));
            var b =
                    ref(
                            snapshots.create(
                                    caller,
                                    "b",
                                    new ResourceSnapshots.Request(
                                            "code", cache.after(), List.of("sample.txt"))));
            String
                    ta =
                            (String)
                                    f.tasks
                                            .submit(
                                                    caller,
                                                    "task-a",
                                                    ContextResourcesTest.request(f, a))
                                            .get("id"),
                    tb =
                            (String)
                                    f.tasks
                                            .submit(
                                                    caller,
                                                    "task-b",
                                                    ContextResourcesTest.request(f, b))
                                            .get("id");
            var ra = ContextResourcesTest.run(f, ta);
            var rb = ContextResourcesTest.run(f, tb);
            assertTrue(snapshots.hasBoundSnapshot(ra));
            assertTrue(snapshots.hasBoundSnapshot(rb));
            var first =
                    threads.submit(
                            () -> snapshots.read(ra, a.resource_id(), "sample.txt", 1, () -> {}));
            var second =
                    threads.submit(
                            () -> snapshots.read(rb, b.resource_id(), "sample.txt", 1, () -> {}));
            assertTrue(first.get().get("text").toString().contains("first version"));
            assertTrue(second.get().get("text").toString().contains("second version"));
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            snapshots.read(
                                                    ra, b.resource_id(), "sample.txt", 1, () -> {}))
                            .status);
            assertTrue(
                    snapshots
                            .search(ra, a.resource_id(), "needle", () -> {})
                            .get("matches")
                            .toString()
                            .contains("needle before"));
            assertFalse(Files.exists(cache.path().resolve("sample.txt")));
            assertEquals(cache.after(), git(cache.path(), "rev-parse", "HEAD"));
        }
    }

    @Test
    void pinnedDiffAndExecutionCoverageRequireBothTaskBindings() throws Exception {
        var cache = cache();
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var snapshots = service(f, env(cache));
            var a =
                    ref(
                            snapshots.create(
                                    caller,
                                    "a",
                                    new ResourceSnapshots.Request(
                                            "code", cache.before(), List.of())));
            var b =
                    ref(
                            snapshots.create(
                                    caller,
                                    "b",
                                    new ResourceSnapshots.Request(
                                            "code", cache.after(), List.of())));
            String id =
                    (String)
                            f.tasks
                                    .submit(caller, "diff", ContextResourcesTest.request(f, a, b))
                                    .get("id");
            var run = ContextResourcesTest.run(f, id);
            var diff = snapshots.diff(run, a.resource_id(), b.resource_id(), "", 0, () -> {});
            assertTrue(diff.get("text").toString().contains("-first version"));
            assertTrue(diff.get("text").toString().contains("+second version"));
            assertEquals(false, diff.get("has_more"));
            String foreign =
                    (String)
                            f.tasks
                                    .submit(caller, "only-head", ContextResourcesTest.request(f, b))
                                    .get("id");
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            snapshots.diff(
                                                    ContextResourcesTest.run(f, foreign),
                                                    a.resource_id(),
                                                    b.resource_id(),
                                                    "",
                                                    0,
                                                    () -> {}))
                            .status);
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            snapshots.diff(
                                    run,
                                    a.resource_id(),
                                    b.resource_id(),
                                    "../escape",
                                    0,
                                    () -> {}));
            f.base.db.update(
                    "INSERT INTO"
                        + " agent_tool_call(call_id,run_id,session_id,execution_epoch,ordinal,provider_call_id,tool_name,arguments_hash,schema_hash,is_write,status,result_json,created_at)"
                        + " VALUES(?,?,?,1,1,'diff','resource_diff','a','s',0,'COMPLETED',?,1)",
                    UUID.randomUUID().toString(),
                    run.id(),
                    run.sessionId(),
                    ApiPlatformTest.JSON.writeValueAsString(Map.of("ok", true, "value", diff)));
            var evidence = f.tasks.execution(caller, id, 1);
            var coverage = (List<Map<String, Object>>) evidence.get("resource_diff_coverage");
            assertEquals(true, coverage.getFirst().get("complete"));
        }
    }

    @Test
    void sourceAuthorityAndIdempotencyDoNotDependOnModelSuppliedIdentityOrMutableBranch()
            throws Exception {
        var cache = cache();
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            f.client("beta");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var foreign = f.access.authenticate(f.key("beta").apiKey(), "tasks:create");
            var env = env(cache);
            var snapshots = service(f, env);
            var request =
                    new ResourceSnapshots.Request("code", cache.before(), List.of("sample.txt"));
            var created = snapshots.create(caller, "one", request);
            assertEquals(created, snapshots.create(caller, "one", request));
            assertEquals(
                    409,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            snapshots.create(
                                                    caller,
                                                    "one",
                                                    new ResourceSnapshots.Request(
                                                            "code",
                                                            cache.after(),
                                                            List.of("sample.txt"))))
                            .status);
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> snapshots.create(foreign, "one", request))
                            .status);
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            snapshots.create(
                                    caller,
                                    "branch",
                                    new ResourceSnapshots.Request("code", "HEAD", List.of())));
            var reference = ref(created);
            String task =
                    (String)
                            f.tasks
                                    .submit(
                                            caller,
                                            "before-disable",
                                            ContextResourcesTest.request(f, reference))
                                    .get("id");
            var run = ContextResourcesTest.run(f, task);
            env.withProperty("agent.resources.sources.code.enabled", "false");
            assertThrows(
                    ApiProblem.class,
                    () -> snapshots.read(run, reference.resource_id(), "sample.txt", 1, () -> {}));
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.tasks.submit(
                                                    caller,
                                                    "after-disable",
                                                    ContextResourcesTest.request(f, reference)))
                            .status);
        }
    }

    @Test
    void connectorRejectsLinksBinaryTraversalAndHonorsCancellation() throws Exception {
        var cache = cache();
        var provider = new GitResourceProvider();
        var entries = provider.entries(cache.path(), cache.before(), () -> {});
        assertFalse(entries.stream().anyMatch(e -> e.path().equals("outside")));
        for (String name :
                List.of(
                        "outside",
                        "binary",
                        "../sample.txt",
                        "/etc/passwd",
                        "sample.txt:other",
                        ".git/config"))
            assertThrows(
                    IllegalArgumentException.class,
                    () -> provider.read(cache.path(), cache.before(), name, () -> {}));
        assertThrows(
                CancellationException.class,
                () ->
                        provider.entries(
                                cache.path(),
                                cache.before(),
                                () -> {
                                    throw new CancellationException();
                                }));
        assertThrows(
                IllegalArgumentException.class,
                () -> provider.validateVersion(cache.path(), "HEAD", () -> {}));
        assertThrows(
                IllegalArgumentException.class,
                () -> provider.validateVersion(cache.path(), "0".repeat(40), () -> {}));
    }

    @Test
    void exactBusinessScopeConcurrentCreationAndDeletionKeepOriginalInputButRevokeFurtherReads()
            throws Exception {
        var cache = cache();
        try (var f = new ApplicationTenantsTest.Fixture();
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            f.enable();
            var alice = f.caller("family:A", "Alice");
            var bob = f.caller("family:A", "Bob");
            var env =
                    env(cache)
                            .withProperty(
                                    "agent.resources.sources.code.business-tenant", "family:A")
                            .withProperty("agent.resources.sources.code.business-subject", "Alice");
            var snapshots = service(f, env);
            var request =
                    new ResourceSnapshots.Request("code", cache.before(), List.of("sample.txt"));
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> snapshots.create(bob, "same", request))
                            .status);
            var one = threads.submit(() -> snapshots.create(alice, "same", request));
            var two = threads.submit(() -> snapshots.create(alice, "same", request));
            assertEquals(one.get(), two.get());
            var reference = ref(one.get());
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_resource_snapshot", Integer.class));
            String task =
                    (String)
                            f.tasks
                                    .submit(
                                            alice,
                                            "task",
                                            ContextResourcesTest.request(f, reference))
                                    .get("id");
            var run = ContextResourcesTest.run(f, task);
            var contexts =
                    (ContextResources) ReflectionTestUtils.getField(f.tasks, "contextResources");
            contexts.delete(alice, reference.resource_id());
            assertTrue(contexts.forRun(run).getFirst().text().contains("first version"));
            assertEquals(
                    410,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            snapshots.read(
                                                    run,
                                                    reference.resource_id(),
                                                    "sample.txt",
                                                    1,
                                                    () -> {}))
                            .status);
            assertEquals(true, snapshots.create(alice, "same", request).get("deleted"));
            assertEquals(
                    410,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.tasks.submit(
                                                    alice,
                                                    "new-task",
                                                    ContextResourcesTest.request(f, reference)))
                            .status);
        }
    }
}
