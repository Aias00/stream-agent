package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.ApiAccess;
import org.streamagent.domain.access.ApiProblem;
import org.streamagent.domain.access.ContextResources;
import org.streamagent.domain.resources.*;
import org.streamagent.domain.review.ReviewDiscussion;
import org.streamagent.domain.review.ReviewDiscussionVirtualDiffProvider;
import org.streamagent.domain.review.ReviewStore;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.resources.GitResourceProvider;

import java.nio.file.*;
import java.util.*;

/** Verifies SnapshotVirtualDiffProvider SPI decoupling between core resources and domain.review. */
class SnapshotVirtualDiffProviderTest {
    @TempDir Path temporary;

    private String git(Path path, String... args) throws Exception {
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
        String output =
                new String(
                        process.getInputStream().readAllBytes(),
                        java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
        return output.strip();
    }

    private record Cache(Path path, String before, String after) {}

    private Cache cache() throws Exception {
        Path repo = temporary.resolve(UUID.randomUUID().toString());
        Files.createDirectory(repo);
        git(repo, "init");
        Files.writeString(repo.resolve("sample.txt"), "before\n");
        git(repo, "add", ".");
        git(repo, "commit", "-m", "first");
        String before = git(repo, "rev-parse", "HEAD");
        Files.writeString(repo.resolve("sample.txt"), "after\n");
        git(repo, "add", ".");
        git(repo, "commit", "-m", "second");
        String after = git(repo, "rev-parse", "HEAD");
        Path bare = temporary.resolve(UUID.randomUUID() + ".git");
        git(repo, "clone", "--bare", repo.toString(), bare.toString());
        return new Cache(bare, before, after);
    }

    private MockEnvironment env(Cache cache) {
        return new MockEnvironment()
                .withProperty("agent.resources.enabled", "true")
                .withProperty("agent.resources.sources.code.enabled", "true")
                .withProperty("agent.resources.sources.code.kind", "git")
                .withProperty("agent.resources.sources.code.location", cache.path().toString())
                .withProperty("agent.resources.sources.code.client-id", "alpha");
    }

    private ResourceSnapshots snapshots(
            ApiPlatformTest.Fixture f,
            MockEnvironment env,
            List<SnapshotVirtualDiffProvider> virtualDiffs) {
        var contexts = ContextResourcesTest.resources(f);
        var service =
                new ResourceSnapshots(
                        contexts,
                        f.access,
                        f.base.db,
                        (TenantGovernance) ReflectionTestUtils.getField(f.tasks, "governance"),
                        env,
                        List.of(new GitResourceProvider()),
                        virtualDiffs);
        var beans = new StaticListableBeanFactory();
        beans.addBean("snapshots", service);
        ReflectionTestUtils.setField(
                contexts, "versionedResources", beans.getBeanProvider(ResourceSnapshots.class));
        return service;
    }

    private static ContextResources.Ref ref(Map<String, Object> created) {
        return ApiPlatformTest.JSON.convertValue(
                created.get("context_ref"), ContextResources.Ref.class);
    }

    @Test
    void resourceSnapshotsWorksWithoutReviewTablesOrVirtualDiffProviders() throws Exception {
        var cache = cache();
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            // Drop all agent_review_* tables to prove ResourceSnapshots has zero review coupling.
            for (String table :
                    f.base.db.queryForList(
                            "SELECT table_name FROM information_schema.tables WHERE"
                                    + " table_schema='PUBLIC' AND table_name LIKE 'AGENT_REVIEW_%'",
                            String.class)) f.base.db.execute("DROP TABLE " + table + " CASCADE");

            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var service = snapshots(f, env(cache), List.of());
            var base =
                    ref(
                            service.create(
                                    caller,
                                    "base",
                                    new ResourceSnapshots.Request(
                                            "code", cache.before(), List.of("sample.txt"))));
            var head =
                    ref(
                            service.create(
                                    caller,
                                    "head",
                                    new ResourceSnapshots.Request(
                                            "code", cache.after(), List.of("sample.txt"))));
            String taskId =
                    (String)
                            f.tasks
                                    .submit(
                                            caller,
                                            "task-no-review",
                                            ContextResourcesTest.request(f, base, head))
                                    .get("id");
            var run = ContextResourcesTest.run(f, taskId);

            // Standard git diff succeeds with zero review schema.
            var diff =
                    service.diff(
                            run, base.resource_id(), head.resource_id(), "sample.txt", 0, () -> {});
            assertTrue(((String) diff.get("text")).contains("+after"));

            // Without ReviewDiscussionVirtualDiffProvider, "review-discussion" falls through to
            // git diff (empty diff for an absent path) and never touches agent_review_evidence.
            var absent =
                    service.diff(
                            run,
                            base.resource_id(),
                            head.resource_id(),
                            "review-discussion",
                            0,
                            () -> {});
            assertEquals("", absent.get("text"));
            assertEquals(false, absent.get("has_more"));
        }
    }

    @Test
    void reviewDiscussionVirtualDiffProviderServesFrozenDiscussionAndDetectsTampering()
            throws Exception {
        var cache = cache();
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.base.db.execute(
                    "CREATE ALIAS IF NOT EXISTS JSON_EXTRACT FOR"
                            + " \"org.streamagent.UnifiedReviewJsonFunctions.extract\"");
            f.base.db.execute(
                    "CREATE ALIAS IF NOT EXISTS JSON_UNQUOTE FOR"
                            + " \"org.streamagent.UnifiedReviewJsonFunctions.unquote\"");
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var provider = new ReviewDiscussionVirtualDiffProvider(f.base.db, f.access);
            var service = snapshots(f, env(cache), List.of(provider));
            var base =
                    ref(
                            service.create(
                                    caller,
                                    "base-disc",
                                    new ResourceSnapshots.Request(
                                            "code", cache.before(), List.of("sample.txt"))));
            var head =
                    ref(
                            service.create(
                                    caller,
                                    "head-disc",
                                    new ResourceSnapshots.Request(
                                            "code", cache.after(), List.of("sample.txt"))));
            String taskId =
                    (String)
                            f.tasks
                                    .submit(
                                            caller,
                                            "task-with-review",
                                            ContextResourcesTest.request(f, base, head))
                                    .get("id");
            var run = ContextResourcesTest.run(f, taskId);

            // Unbound snapshot pair must fail cleanly with REVIEW_DISCUSSION_NOT_BOUND.
            assertEquals(
                    "REVIEW_DISCUSSION_NOT_BOUND",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            service.diff(
                                                    run,
                                                    base.resource_id(),
                                                    head.resource_id(),
                                                    "review-discussion",
                                                    0,
                                                    () -> {}))
                            .code);

            // Bind frozen PR discussion snapshot & digest.
            String eventId = UUID.randomUUID().toString();
            var snapshotJson =
                    ApiPlatformTest.JSON.valueToTree(
                            Map.of(
                                    "body",
                                    "PR summary body",
                                    "discussion",
                                    List.of(Map.of("author", "alice", "body", "LGTM?"))));
            String discussionText = ReviewDiscussion.text(snapshotJson);
            String discussionSha = ApiAccess.hash(discussionText);
            long now = f.base.store.now();
            f.base.db.update(
                    "INSERT INTO agent_review_event("
                        + "event_id,scope_key,repository,item_number,kind,head_sha,base_sha,"
                        + "policy_hash,dedup_hash,event_key,source,snapshot_json,state,"
                        + "protocol_version,diagnostic,lease_until,lease_epoch,created_at,updated_at)"
                        + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,2,'NONE',0,1,?,?)",
                    eventId,
                    ReviewStore.scope(caller),
                    "fixture/review",
                    99,
                    "PR",
                    cache.after(),
                    cache.before(),
                    "a".repeat(64),
                    ApiAccess.hash(eventId),
                    "java:" + eventId,
                    "GITHUB",
                    snapshotJson.toString(),
                    "RUNNING",
                    now,
                    now);
            f.base.db.update(
                    "INSERT INTO"
                        + " agent_review_evidence(event_id,refs_json,comparison_json,created_at)"
                        + " VALUES(?,?,?,?)",
                    eventId,
                    "[]",
                    ApiPlatformTest.JSON.writeValueAsString(
                            Map.of(
                                    "resource_id", head.resource_id(),
                                    "base_resource_id", base.resource_id(),
                                    "discussion_sha256", discussionSha)),
                    now);

            var page =
                    service.diff(
                            run,
                            base.resource_id(),
                            head.resource_id(),
                            "review-discussion",
                            0,
                            () -> {});
            assertEquals(discussionText, page.get("text"));
            assertEquals(discussionSha, page.get("sha256"));
            assertEquals(false, page.get("has_more"));

            // Tampering snapshot_json without matching digest must fail closed with 409.
            f.base.db.update(
                    "UPDATE agent_review_event SET snapshot_json=? WHERE event_id=?",
                    ApiPlatformTest.JSON.writeValueAsString(Map.of("body", "tampered")),
                    eventId);
            assertEquals(
                    "REVIEW_DISCUSSION_CHANGED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            service.diff(
                                                    run,
                                                    base.resource_id(),
                                                    head.resource_id(),
                                                    "review-discussion",
                                                    0,
                                                    () -> {}))
                            .code);
        }
    }

    @Test
    void duplicateVirtualDiffProviderPathFailsClosedAtStartup() throws Exception {
        var cache = cache();
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            SnapshotVirtualDiffProvider p1 =
                    new SnapshotVirtualDiffProvider() {
                        @Override
                        public String virtualPath() {
                            return "custom-virtual";
                        }

                        @Override
                        public VersionedResourceProvider.DiffPage readPage(
                                String baseId,
                                String headId,
                                int offset,
                                int maxChars,
                                Runnable guard) {
                            throw new UnsupportedOperationException();
                        }
                    };
            SnapshotVirtualDiffProvider p2 =
                    new SnapshotVirtualDiffProvider() {
                        @Override
                        public String virtualPath() {
                            return "custom-virtual";
                        }

                        @Override
                        public VersionedResourceProvider.DiffPage readPage(
                                String baseId,
                                String headId,
                                int offset,
                                int maxChars,
                                Runnable guard) {
                            throw new UnsupportedOperationException();
                        }
                    };
            assertThrows(
                    IllegalArgumentException.class,
                    () -> snapshots(f, env(cache), List.of(p1, p2)));
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MYSQL_TEST_URL", matches = ".+")
    void reviewDiscussionVirtualDiffProviderWorksNativelyOnMySql84() throws Exception {
        var cache = cache();
        try (var f = new ApiPlatformTest.Fixture(System.getenv("MYSQL_TEST_URL"))) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var provider = new ReviewDiscussionVirtualDiffProvider(f.base.db, f.access);
            var service = snapshots(f, env(cache), List.of(provider));
            var base =
                    ref(
                            service.create(
                                    caller,
                                    "mysql-base-disc",
                                    new ResourceSnapshots.Request(
                                            "code", cache.before(), List.of("sample.txt"))));
            var head =
                    ref(
                            service.create(
                                    caller,
                                    "mysql-head-disc",
                                    new ResourceSnapshots.Request(
                                            "code", cache.after(), List.of("sample.txt"))));
            String taskId =
                    (String)
                            f.tasks
                                    .submit(
                                            caller,
                                            "mysql-task-review",
                                            ContextResourcesTest.request(f, base, head))
                                    .get("id");
            var run = ContextResourcesTest.run(f, taskId);
            String eventId = UUID.randomUUID().toString();
            var snapshotJson =
                    ApiPlatformTest.JSON.valueToTree(
                            Map.of("body", "MySQL native discussion", "discussion", List.of()));
            String discussionText = ReviewDiscussion.text(snapshotJson);
            String discussionSha = ApiAccess.hash(discussionText);
            long now = f.base.store.now();
            f.base.db.update(
                    "INSERT INTO agent_review_event("
                        + "event_id,scope_key,repository,item_number,kind,head_sha,base_sha,"
                        + "policy_hash,dedup_hash,event_key,source,snapshot_json,state,"
                        + "protocol_version,diagnostic,lease_until,lease_epoch,created_at,updated_at)"
                        + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,2,'NONE',0,1,?,?)",
                    eventId,
                    ReviewStore.scope(caller),
                    "fixture/review",
                    902,
                    "PR",
                    cache.after(),
                    cache.before(),
                    "a".repeat(64),
                    ApiAccess.hash(eventId),
                    "java:" + eventId,
                    "GITHUB",
                    snapshotJson.toString(),
                    "RUNNING",
                    now,
                    now);
            f.base.db.update(
                    "INSERT INTO"
                        + " agent_review_evidence(event_id,refs_json,comparison_json,created_at)"
                        + " VALUES(?,?,?,?)",
                    eventId,
                    "[]",
                    ApiPlatformTest.JSON.writeValueAsString(
                            Map.of(
                                    "resource_id", head.resource_id(),
                                    "base_resource_id", base.resource_id(),
                                    "discussion_sha256", discussionSha)),
                    now);

            var page =
                    service.diff(
                            run,
                            base.resource_id(),
                            head.resource_id(),
                            "review-discussion",
                            0,
                            () -> {});
            assertEquals(discussionText, page.get("text"));
            assertEquals(discussionSha, page.get("sha256"));
            assertEquals(false, page.get("has_more"));
        }
    }
}
