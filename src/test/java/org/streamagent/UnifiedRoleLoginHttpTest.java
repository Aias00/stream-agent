package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpCookie;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.admin.*;
import org.streamagent.domain.review.*;
import org.streamagent.domain.security.*;

import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.*;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.deployment.role=all",
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:unified-role-http;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=",
            "agent.auth.issuer=",
            "agent.auth.audience=",
            "agent.auth.jwk-set-uri=",
            "agent.login.enabled=true",
            "agent.login.unified-enabled=true",
            "agent.login.cookie-secure=true",
            "agent.login.public-origin=https://console.fixture",
            "agent.login.attempts-per-address=1000",
            "agent.admin.console-enabled=true",
            "agent.admin.key=" + AdminConsoleSecurityTest.KEY,
            "agent.admin.cookie-secure=true",
            "agent.organization.require-managed=true",
            "agent.api.enabled=true",
            "agent.api.work-items-enabled=true",
            "agent.api.review-business-enabled=true",
            "agent.database.http-concurrency=4",
            "spring.datasource.hikari.maximum-pool-size=4",
            "agent.worker.poll-ms=600000",
            "agent.worker.drain-ms=0"
        })
class UnifiedRoleLoginHttpTest {
    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired UserLogins logins;
    @Autowired OrganizationAccess organizations;
    @Autowired PlatformAuthorities authorities;
    @Autowired UnifiedBrowserSecurity browser;
    @Autowired TransactionTemplate tx;
    @Autowired BrowserReviewAccess mappings;
    @Autowired AdminAudit audit;
    @Autowired org.springframework.context.ApplicationContext applicationContext;
    @Autowired TenantAdministration delegates;
    static final ObjectMapper JSON = new ObjectMapper();
    static final String PASSWORD = "Fixture-password-2026!";

    record User(String tenant, String id, String name) {}

    record Login(String cookie, String token, String csrf, String key) {}

    String base() {
        return "http://127.0.0.1:" + port;
    }

    HttpResponse<String> request(
            String method, String path, Object body, Map<String, String> headers) throws Exception {
        var b = HttpRequest.newBuilder(URI.create(base() + path));
        headers.forEach(b::header);
        if (body != null) b.header("Content-Type", "application/json");
        b.method(
                method,
                body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    User user(String prefix, boolean change) {
        String tenant = prefix + UUID.randomUUID().toString().substring(0, 8);
        organizations.update(
                new OrganizationAccess.Organization(tenant, 0, tenant, true, true, 0), "fixture");
        organizations.updateRole(
                tenant,
                new OrganizationAccess.Role(
                        "member", 0, "普通用户", true, Set.of("runs:read", "runs:execute"), null, 0),
                "fixture");
        var account =
                logins.create(
                        tenant,
                        new UserLogins.Created("user", tenant, PASSWORD, change, Set.of("member")),
                        "fixture");
        return new User(tenant, account.userId(), "user");
    }

    Login login(User u) throws Exception {
        var r =
                request(
                        "POST",
                        "/api/login/password",
                        Map.of("tenant", u.tenant(), "loginName", u.name(), "password", PASSWORD),
                        Map.of("Origin", base()));
        assertEquals(200, r.statusCode(), r.body());
        var b = JSON.readTree(r.body());
        String cookie =
                r.headers().allValues("set-cookie").stream()
                        .filter(
                                s ->
                                        s.startsWith("stream_user_login=")
                                                && !s.startsWith("stream_user_login=;"))
                        .findFirst()
                        .orElseThrow()
                        .split(";", 2)[0];
        assertTrue(
                r.headers().allValues("set-cookie").stream()
                        .anyMatch(s -> s.contains("Path=/api;")),
                r.headers().toString());
        return new Login(
                cookie,
                b.path("accessToken").asText(),
                b.path("csrfToken").asText(),
                b.path("accountKey").asText());
    }

    Map<String, String> read(Login l) {
        return Map.of("Cookie", l.cookie());
    }

    Map<String, String> write(Login l) {
        return Map.of("Cookie", l.cookie(), "Origin", base(), "X-CSRF-Token", l.csrf());
    }

    PlatformAuthorities.Change change(User u, boolean enabled, long revision) {
        return new PlatformAuthorities.Change(
                UUID.randomUUID().toString(),
                revision,
                u.tenant(),
                u.id(),
                logins.account(u.tenant(), u.id()).revision(),
                enabled,
                "fixture-reviewed-explicit-account");
    }

    void bootstrap(User u) {
        // Fresh authority per test without touching any account/history. Only fixture database
        // writes.
        db.update("UPDATE agent_platform_administrator SET enabled=FALSE");
        authorities.apply(change(u, true, authorities.revision()), "origin-fixture", true);
    }

    String actor(User u) {
        return PlatformAuthorities.actor(u.tenant(), u.id());
    }

    @Test
    void sameAccountSessionAndLiveAuthorityRejectEveryLegacyBypass() throws Exception {
        User admin = user("admin", false), ordinary = user("ordinary", false);
        bootstrap(admin);
        Login a = login(admin), o = login(ordinary);
        assertEquals(
                401, request("GET", "/api/admin/console/overview", null, Map.of()).statusCode());
        assertEquals(
                403, request("GET", "/api/admin/console/overview", null, read(o)).statusCode());
        assertEquals(
                200, request("GET", "/api/admin/console/overview", null, read(a)).statusCode());
        assertEquals(
                "administrator",
                JSON.readTree(request("GET", "/api/login/session", null, read(a)).body())
                        .path("uiRole")
                        .asText());
        assertEquals(
                "ordinary-user",
                JSON.readTree(request("GET", "/api/login/session", null, read(o)).body())
                        .path("uiRole")
                        .asText());
        assertEquals(
                200,
                request(
                                "GET",
                                "/api/admin/console/overview",
                                null,
                                Map.of("Authorization", "Bearer " + a.token()))
                        .statusCode());
        assertEquals(
                401,
                request(
                                "GET",
                                "/api/admin/console/overview",
                                null,
                                Map.of(
                                        "Authorization",
                                        "Bearer forged.jwt.administrator",
                                        "X-Role",
                                        "administrator"))
                        .statusCode());
        assertEquals(
                403,
                request(
                                "GET",
                                "/api/admin/console/overview",
                                null,
                                Map.of(
                                        "Cookie",
                                        o.cookie(),
                                        "X-Role",
                                        "administrator",
                                        "X-Admin-Key",
                                        AdminConsoleSecurityTest.KEY))
                        .statusCode());
        assertEquals(
                401,
                request(
                                "GET",
                                "/api/admin/console/overview",
                                null,
                                Map.of("Cookie", "stream_agent_admin=" + "a".repeat(43)))
                        .statusCode());
        assertEquals(
                410,
                request(
                                "POST",
                                "/api/admin/console/login",
                                Map.of("key", AdminConsoleSecurityTest.KEY),
                                Map.of("Origin", base()))
                        .statusCode());
        assertEquals(
                401,
                request(
                                "GET",
                                "/api/admin/tasks/summary",
                                null,
                                Map.of("X-Admin-Key", AdminConsoleSecurityTest.KEY))
                        .statusCode());
        assertEquals(
                403,
                request(
                                "PUT",
                                "/api/admin/tenants/any/quota",
                                Map.of(
                                        "maxActiveRuns",
                                        1,
                                        "dailyTokens",
                                        100,
                                        "monthlyTokens",
                                        200),
                                read(a))
                        .statusCode());
        assertEquals(
                401,
                request(
                                "PUT",
                                "/api/admin/tenants/any/quota",
                                Map.of(
                                        "maxActiveRuns",
                                        1,
                                        "dailyTokens",
                                        100,
                                        "monthlyTokens",
                                        200),
                                Map.of(
                                        "Origin",
                                        base(),
                                        "X-Admin-Key",
                                        AdminConsoleSecurityTest.KEY))
                        .statusCode());
        var forged = new HashMap<>(write(a));
        forged.put("Origin", "https://attacker.invalid");
        assertEquals(
                403,
                request(
                                "POST",
                                "/api/admin/console/platform-authority/plan",
                                change(ordinary, true, authorities.revision()),
                                forged)
                        .statusCode());
        forged = new HashMap<>(write(a));
        forged.put("Sec-Fetch-Site", "cross-site");
        assertEquals(
                403,
                request(
                                "POST",
                                "/api/admin/console/platform-authority/plan",
                                change(ordinary, true, authorities.revision()),
                                forged)
                        .statusCode());
        assertEquals(
                403,
                request(
                                "POST",
                                "/api/admin/console/platform-authority/plan",
                                change(ordinary, true, authorities.revision()),
                                read(a))
                        .statusCode());
        assertEquals(
                200,
                request(
                                "POST",
                                "/api/admin/console/platform-authority/plan",
                                change(ordinary, true, authorities.revision()),
                                write(a))
                        .statusCode());
        var insecure =
                MockServerHttpRequest.get("http://unsafe.invalid/api/admin/console/overview")
                        .cookie(new HttpCookie("stream_user_login", a.cookie().split("=", 2)[1]))
                        .build();
        assertEquals(
                403,
                assertThrows(
                                AdminSecurity.Rejected.class,
                                () -> browser.administrator(insecure, false))
                        .status
                        .value());
        // Promote and downgrade against canonical state; the old token is deliberately retained.
        authorities.apply(change(ordinary, true, authorities.revision()), actor(admin), false);
        assertEquals(
                200, request("GET", "/api/admin/console/overview", null, read(o)).statusCode());
        authorities.apply(change(admin, false, authorities.revision()), actor(ordinary), false);
        assertEquals(
                403,
                request(
                                "GET",
                                "/api/admin/console/overview",
                                null,
                                Map.of("Authorization", "Bearer " + a.token()))
                        .statusCode());
        assertEquals(
                "ordinary-user",
                JSON.readTree(request("GET", "/api/login/session", null, read(a)).body())
                        .path("uiRole")
                        .asText());
        assertEquals(204, request("POST", "/api/login/logout", Map.of(), write(o)).statusCode());
        assertEquals(
                401, request("GET", "/api/admin/console/overview", null, read(o)).statusCode());
    }

    @Test
    void expiryRevocationDisabledMembershipAndMandatoryPasswordAreLive() throws Exception {
        User u = user("gates", false);
        bootstrap(u);
        Login l = login(u);
        db.update("UPDATE agent_login_session SET expires_at=1 WHERE tenant_id=?", u.tenant());
        assertEquals(
                401, request("GET", "/api/admin/console/overview", null, read(l)).statusCode());
        l = login(u);
        db.update("UPDATE agent_login_session SET revoked=1 WHERE tenant_id=?", u.tenant());
        assertEquals(
                401, request("GET", "/api/admin/console/overview", null, read(l)).statusCode());
        l = login(u);
        db.update(
                "UPDATE agent_user_account SET password_revision=password_revision+1 WHERE"
                        + " tenant_id=?",
                u.tenant());
        assertEquals(
                401, request("GET", "/api/admin/console/overview", null, read(l)).statusCode());
        l = login(u);
        db.update("UPDATE agent_org_member SET enabled=0 WHERE tenant_id=?", u.tenant());
        assertTrue(
                Set.of(401, 403)
                        .contains(
                                request("GET", "/api/admin/console/overview", null, read(l))
                                        .statusCode()));
        db.update("UPDATE agent_org_member SET enabled=1 WHERE tenant_id=?", u.tenant());
        db.update("UPDATE agent_user_account SET enabled=0 WHERE tenant_id=?", u.tenant());
        assertEquals(
                401, request("GET", "/api/admin/console/overview", null, read(l)).statusCode());
        User must = user("must", true);
        bootstrap(must);
        Login m = login(must);
        assertEquals(
                403, request("GET", "/api/admin/console/overview", null, read(m)).statusCode());
        assertEquals(403, request("GET", "/api/business/reviews", null, read(m)).statusCode());
    }

    @Test
    void lastAdminConcurrentRevokeAndRevisionIdempotenceAreAudited() throws Exception {
        User a = user("first", false), b = user("second", false);
        bootstrap(a);
        var promote = change(b, true, authorities.revision());
        long before = authorities.revision();
        assertEquals(false, authorities.plan(promote).get("writes"));
        assertEquals(before, authorities.revision());
        long revision = authorities.apply(promote, actor(a), false);
        assertEquals(revision, authorities.apply(promote, actor(a), false));
        assertThrows(
                UserLogins.Rejected.class,
                () -> authorities.apply(change(b, false, before), actor(a), false));
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var tasks = new ArrayList<Future<Boolean>>();
            for (User u : List.of(a, b))
                tasks.add(
                        pool.submit(
                                () -> {
                                    gate.await();
                                    try {
                                        authorities.apply(
                                                change(u, false, revision), actor(a), false);
                                        return true;
                                    } catch (UserLogins.Rejected e) {
                                        return false;
                                    }
                                }));
            gate.countDown();
            assertEquals(
                    1,
                    tasks.stream()
                            .filter(
                                    f -> {
                                        try {
                                            return f.get(15, TimeUnit.SECONDS);
                                        } catch (Exception e) {
                                            throw new RuntimeException(e);
                                        }
                                    })
                            .count());
        }
        User last = authorities.administrator(a.tenant(), a.id()) ? a : b;
        assertEquals(
                "last_platform_administrator",
                assertThrows(
                                UserLogins.Rejected.class,
                                () ->
                                        authorities.apply(
                                                change(last, false, authorities.revision()),
                                                actor(last),
                                                false))
                        .code);
        var account = logins.account(last.tenant(), last.id());
        assertThrows(
                UserLogins.Rejected.class,
                () ->
                        logins.update(
                                last.tenant(),
                                last.id(),
                                account.revision(),
                                "disabled",
                                false,
                                actor(last)));
        var member = organizations.member(last.tenant(), last.id());
        assertThrows(
                UserLogins.Rejected.class,
                () ->
                        organizations.updateMember(
                                last.tenant(),
                                new OrganizationAccess.Member(
                                        last.id(),
                                        member.revision(),
                                        "disabled",
                                        false,
                                        member.roleIds(),
                                        0),
                                actor(last)));
        assertTrue(
                db.queryForObject(
                                "SELECT COUNT(*) FROM agent_admin_audit WHERE"
                                        + " action_name='platform_admin_changed'",
                                Integer.class)
                        > 0);
    }

    @Test
    void tenantDelegationRoleNamesAndUnfinishedInvitationNeverConferPlatformAuthority()
            throws Exception {
        User admin = user("delegated", false);
        bootstrap(admin);
        organizations.updateRole(
                admin.tenant(),
                new OrganizationAccess.Role(
                        "named-admin",
                        0,
                        "administrator",
                        true,
                        Set.of("runs:read", "runs:execute"),
                        Set.of("default"),
                        0),
                actor(admin));
        var created =
                logins.create(
                        admin.tenant(),
                        new UserLogins.Created(
                                "delegate", "delegate", PASSWORD, false, Set.of("named-admin")),
                        actor(admin));
        User delegate = new User(admin.tenant(), created.userId(), "delegate");
        delegates.updateGrant(
                admin.tenant(),
                new TenantAdministration.Grant(
                        delegate.id(),
                        0,
                        true,
                        Set.of("accounts", "credentials", "members", "roles"),
                        Set.of("runs:read", "runs:execute"),
                        Set.of("default"),
                        0),
                actor(admin));
        Login ordinary = login(delegate);
        assertEquals(
                403,
                request("GET", "/api/admin/console/overview", null, read(ordinary)).statusCode());
        assertEquals(
                "ordinary-user",
                JSON.readTree(request("GET", "/api/login/session", null, read(ordinary)).body())
                        .path("uiRole")
                        .asText());
        var target = logins.account(admin.tenant(), admin.id());
        assertThrows(
                TenantAdministration.Denied.class,
                () ->
                        delegates.resetPassword(
                                "Bearer " + ordinary.token(),
                                admin.id(),
                                new UserLogins.Password(
                                        "different-fixture-password!", false, target.revision())));
        var pending =
                logins.create(
                        admin.tenant(),
                        new UserLogins.Created(
                                "pending", "pending", null, false, Set.of("named-admin")),
                        actor(admin));
        var pendingUser = new User(admin.tenant(), pending.userId(), "pending");
        assertEquals(
                "administrator_login_not_ready",
                assertThrows(
                                UserLogins.Rejected.class,
                                () ->
                                        authorities.plan(
                                                change(pendingUser, true, authorities.revision())))
                        .code);
        var noRoles =
                logins.create(
                        admin.tenant(),
                        new UserLogins.Created("no-roles", "no-roles", PASSWORD, false, Set.of()),
                        actor(admin));
        Login unassigned = login(new User(admin.tenant(), noRoles.userId(), "no-roles"));
        assertEquals(
                403,
                request("GET", "/api/admin/console/overview", null, read(unassigned)).statusCode());
    }

    @Test
    void bothMappedRolesAdmitReadAndPauseThroughRealNativeAuthorizationWithoutExternalWrites()
            throws Exception {
        var context = applicationContext;
        var access = context.getBean(org.streamagent.domain.access.ApiAccess.class);
        var tenancy = context.getBean(org.streamagent.domain.access.ApplicationTenants.class);
        var store = context.getBean(org.streamagent.domain.review.ReviewStore.class);
        var controller = context.getBean(org.streamagent.gateway.api.ReviewConsoleController.class);
        User administrator = user("native-admin", false),
                ordinary = user("native-user", false),
                other = user("native-other", false);
        bootstrap(administrator);
        Login adminLogin = login(administrator),
                userLogin = login(ordinary),
                otherLogin = login(other);
        String client = "native-browser-fixture",
                repo = "fixture/native-allowed",
                capability = "native-review-fixture";
        var schema = JSON.readTree("{\"type\":\"object\",\"additionalProperties\":true}");
        context.getBean(org.streamagent.domain.admin.AgentConfiguration.class)
                .create(
                        new org.streamagent.domain.admin.AgentConfiguration.Configuration(
                                capability,
                                0,
                                "Native review fixture",
                                "Return JSON",
                                true,
                                16000,
                                0,
                                1,
                                16000,
                                2048,
                                64000,
                                List.of(),
                                1,
                                0,
                                0),
                        "fixture");
        access.register(
                new org.streamagent.domain.access.ApiAccess.Capability(
                        capability, "1", capability, schema, schema, 120),
                "fixture");
        var scopes =
                Set.of(
                        "work:read",
                        "work:write",
                        "work:execute",
                        "tasks:create",
                        "tasks:read",
                        "work:report",
                        "context:read",
                        "context:write");
        access.save(
                new org.streamagent.domain.access.ApiAccess.Client(
                        client,
                        "Native fixture",
                        "test",
                        true,
                        0,
                        Set.of(capability + "@1"),
                        scopes,
                        10,
                        1,
                        1000,
                        10000,
                        120),
                "fixture");
        var policy = tenancy.get(client);
        tenancy.save(
                client,
                new org.streamagent.domain.access.ApplicationTenants.Policy(
                        client,
                        true,
                        true,
                        policy.revision(),
                        policy.tenant(),
                        policy.subject(),
                        policy.maxTenants(),
                        policy.maxSubjectsPerTenant()),
                "fixture");
        String scope =
                org.streamagent.domain.review.ReviewStore.scope(
                        new org.streamagent.domain.access.ApiAccess.Principal(
                                client, "", Set.of(), "engineering", "fixture"));
        db.update(
                "INSERT INTO"
                    + " agent_api_business_tenant(client_id,tenant_hash,business_tenant,created_at)"
                    + " VALUES(?,?,?,1)",
                client,
                org.streamagent.domain.access.ApiAccess.hash("engineering"),
                "engineering");
        db.update(
                "INSERT INTO"
                    + " agent_api_business_subject(client_id,tenant_hash,subject_hash,business_subject,created_at)"
                    + " VALUES(?,?,?,?,1)",
                client,
                org.streamagent.domain.access.ApiAccess.hash("engineering"),
                org.streamagent.domain.access.ApiAccess.hash("fixture"),
                "fixture");
        db.update(
                "INSERT INTO"
                    + " agent_review_repository(scope_key,repository,client_id,business_tenant,business_subject,capability_id,capability_version,policy_hash,publication,enabled,resource_source)"
                    + " VALUES(?,?,?,?,?,?,?,?,'advice_only',TRUE,'')",
                scope,
                repo,
                client,
                "engineering",
                "fixture",
                capability,
                "1",
                "c".repeat(64));
        db.update(
                "INSERT INTO agent_review_consumer VALUES(?,'JAVA',?,1,'fixture',1)", repo, scope);
        for (User user : List.of(administrator, ordinary))
            tx.executeWithoutResult(
                    s ->
                            mappings.apply(
                                    new BrowserReviewAccess.Mapping(
                                            UUID.randomUUID().toString(),
                                            user.tenant(),
                                            user.id(),
                                            1,
                                            scope,
                                            repo,
                                            client,
                                            "engineering",
                                            "fixture",
                                            0,
                                            true,
                                            "fixture-explicit-original-business-scope"),
                                    authorities,
                                    audit,
                                    actor(administrator)));
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        org.streamagent.domain.review.ReviewGitHub transport =
                new org.streamagent.domain.review.ReviewGitHub() {
                    public com.fasterxml.jackson.databind.JsonNode get(String path) {
                        reads.incrementAndGet();
                        if (path.contains("/comments")) return JSON.createArrayNode();
                        if (!path.equals("/repos/" + repo + "/issues/1"))
                            throw new AssertionError("unexpected fixture source path");
                        return JSON.createObjectNode()
                                .put("number", 1)
                                .put("state", "open")
                                .put("title", "Local native fixture issue")
                                .put("body", "No external write")
                                .put("updated_at", "2026-11-17T00:00:00Z");
                    }

                    public com.fasterxml.jackson.databind.JsonNode post(
                            String path, com.fasterxml.jackson.databind.JsonNode body) {
                        throw new AssertionError("publication is forbidden in this fixture");
                    }
                };
        var business =
                new org.streamagent.domain.review.ReviewBusiness(
                        store,
                        context.getBean(org.streamagent.domain.access.WorkItems.class),
                        context.getBean(org.streamagent.domain.access.ApiTasks.class),
                        context.getBean(org.streamagent.domain.access.ContextResources.class),
                        new org.streamagent.domain.review.ReviewCollector(transport, JSON),
                        context.getBean(org.streamagent.domain.review.ReviewEvidence.class),
                        context.getBean(org.streamagent.domain.review.ReviewFollowups.class),
                        context.getBean(org.streamagent.domain.review.ReviewRecovery.class),
                        context.getBean(org.streamagent.domain.review.ReviewAdmission.class),
                        context.getBean(org.streamagent.domain.review.ReviewProblems.class));
        var directory = java.nio.file.Files.createTempDirectory("unified-native-fixture-");
        var probe = directory.resolve("probe.py");
        var key = directory.resolve("work-key");
        java.nio.file.Files.writeString(
                probe,
                "#!/usr/bin/env python3\n"
                    + "import json,datetime\n"
                    + "print(json.dumps({'observed_at':datetime.datetime.now(datetime.timezone.utc).isoformat().replace('+00:00','Z'),'java':{'ActiveState':'inactive','MainPID':'0'},'stray_java_pids':[],'active_business_execution_containers':[],'jar_sha256':'e472c8569fb525c4b8c8ef5687a975d83390bc8dbf493da3dd18768d9d4c3b98','containers':[{'running':False,'status':'exited'},{'running':False,'status':'exited'}]}))\n");
        assertTrue(probe.toFile().setExecutable(true, true));
        var credential =
                access.issue(
                        client,
                        new org.streamagent.domain.access.ApiAccess.KeyRequest(
                                scopes, System.currentTimeMillis() + 3600000),
                        "fixture");
        java.nio.file.Files.writeString(key, credential.apiKey());
        var guard =
                new org.streamagent.bootstrap.deployment.LocalExecutionGuard(
                        db, JSON, probe.toString(), 1);
        var nativeExecution =
                new org.streamagent.domain.review.ReviewNativeExecution(
                        store,
                        business,
                        context.getBean(org.streamagent.domain.review.ReviewScheduleBridge.class),
                        guard,
                        key.toString(),
                        key.toString());
        org.springframework.test.util.ReflectionTestUtils.setField(
                nativeExecution, "role", "gateway");
        Object previous =
                org.springframework.test.util.ReflectionTestUtils.getField(
                        store, "nativeExecution");
        // H2 lacks MySQL's encoding-qualified CHAR cast. Preserve the SQL predicate and
        // transaction datasource; only adapt that cast to H2's unbounded UTF-8 VARCHAR.
        Object previousDb = org.springframework.test.util.ReflectionTestUtils.getField(store, "db");
        var h2ReviewDb =
                new JdbcTemplate(db.getDataSource()) {
                    @Override
                    public List<Map<String, Object>> queryForList(String sql, Object... args) {
                        return super.queryForList(
                                sql.replace(" AS CHAR CHARACTER SET utf8mb4", " AS VARCHAR"), args);
                    }
                };
        org.springframework.test.util.ReflectionTestUtils.setField(store, "db", h2ReviewDb);
        var factory = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        factory.registerSingleton("native", nativeExecution);
        org.springframework.test.util.ReflectionTestUtils.setField(
                store,
                "nativeExecution",
                factory.getBeanProvider(org.streamagent.domain.review.ReviewNativeExecution.class));
        org.springframework.test.util.ReflectionTestUtils.setField(
                controller, "execution", nativeExecution);
        try {
            var body = Map.of("scope", scope, "repository", repo, "number", 1, "kind", "ISSUE");
            assertEquals(
                    403,
                    request("POST", "/api/business/reviews/intake", body, write(otherLogin))
                            .statusCode());
            assertEquals(0, reads.get());
            var admitted = request("POST", "/api/business/reviews/intake", body, write(userLogin));
            assertEquals(200, admitted.statusCode(), admitted.body());
            String event = JSON.readTree(admitted.body()).path("event_id").asText();
            assertFalse(event.isBlank());
            assertEquals("PENDING", JSON.readTree(admitted.body()).path("state").asText());
            var same = request("POST", "/api/business/reviews/intake", body, write(adminLogin));
            assertEquals(200, same.statusCode(), same.body());
            assertEquals(event, JSON.readTree(same.body()).path("event_id").asText());
            assertEquals(
                    1,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_review_event WHERE scope_key=?",
                            Integer.class,
                            scope));
            db.execute(
                    "CREATE ALIAS IF NOT EXISTS JSON_EXTRACT FOR"
                            + " \"org.streamagent.UnifiedReviewJsonFunctions.extract\"");
            db.execute(
                    "CREATE ALIAS IF NOT EXISTS JSON_UNQUOTE FOR"
                            + " \"org.streamagent.UnifiedReviewJsonFunctions.unquote\"");
            db.execute(
                    "CREATE ALIAS IF NOT EXISTS SHA2 FOR"
                            + " \"org.streamagent.UnifiedReviewJsonFunctions.sha2\"");
            var detail =
                    request(
                            "GET",
                            "/api/business/reviews/events/" + event + "?scope=" + scope,
                            null,
                            read(userLogin));
            assertEquals(200, detail.statusCode(), detail.body());
            assertTrue(detail.body().contains("Local native fixture issue"));
            assertEquals(
                    200,
                    request(
                                    "POST",
                                    "/api/business/reviews/events/"
                                            + event
                                            + "/policy?scope="
                                            + scope,
                                    Map.of(
                                            "expected_revision",
                                            0,
                                            "paused",
                                            true,
                                            "reason",
                                            "mapped ordinary pause"),
                                    write(userLogin))
                            .statusCode());
            assertEquals(
                    409,
                    request(
                                    "POST",
                                    "/api/business/reviews/events/"
                                            + event
                                            + "/advance?scope="
                                            + scope,
                                    Map.of(),
                                    write(userLogin))
                            .statusCode());
            assertEquals(
                    200,
                    request(
                                    "POST",
                                    "/api/business/reviews/events/"
                                            + event
                                            + "/policy?scope="
                                            + scope,
                                    Map.of(
                                            "expected_revision",
                                            1,
                                            "paused",
                                            false,
                                            "reason",
                                            "same mapped admin resume"),
                                    write(adminLogin))
                            .statusCode());
            db.update("UPDATE agent_review_event SET state='DONE' WHERE event_id=?", event);
            var done =
                    request(
                            "POST",
                            "/api/business/reviews/events/" + event + "/advance?scope=" + scope,
                            Map.of(),
                            write(userLogin));
            assertEquals(409, done.statusCode(), done.body());
            assertTrue(done.body().contains("REVIEW_NOT_CLAIMABLE"));
            assertEquals(
                    "DONE",
                    db.queryForObject(
                            "SELECT state FROM agent_review_event WHERE event_id=?",
                            String.class,
                            event));
            assertEquals(
                    0,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task WHERE client_id=?",
                            Integer.class,
                            client));
            assertEquals(
                    0,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_review_delivery WHERE scope_key=?",
                            Integer.class,
                            scope));
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(
                    store, "nativeExecution", previous);
            org.springframework.test.util.ReflectionTestUtils.setField(store, "db", previousDb);
            org.springframework.test.util.ReflectionTestUtils.setField(
                    controller, "execution", null);
            java.nio.file.Files.deleteIfExists(key);
            java.nio.file.Files.deleteIfExists(probe);
            java.nio.file.Files.deleteIfExists(directory);
        }
    }

    @Test
    void caseInsensitiveBindingColumnsCannotMergeTwoCanonicalTenantIdentities() throws Exception {
        User lower = user("case-scope-", false);
        bootstrap(lower);
        String upperTenant = lower.tenant().toUpperCase(Locale.ROOT);
        organizations.update(
                new OrganizationAccess.Organization(upperTenant, 0, upperTenant, true, true, 0),
                "fixture");
        organizations.updateRole(
                upperTenant,
                new OrganizationAccess.Role(
                        "member", 0, "ordinary", true, Set.of("runs:read"), null, 0),
                "fixture");
        organizations.updateMember(
                upperTenant,
                new OrganizationAccess.Member(lower.id(), 0, "upper", true, Set.of("member"), 0),
                "fixture");
        db.update(
                "INSERT INTO"
                    + " agent_user_account(tenant_id,user_id,login_name,revision,display_name,enabled,password_hash,password_revision,password_change_required,updated_at)"
                    + " SELECT"
                    + " ?,user_id,login_name,revision,display_name,enabled,password_hash,password_revision,password_change_required,updated_at"
                    + " FROM agent_user_account WHERE tenant_id=? AND user_id=?",
                upperTenant,
                lower.tenant(),
                lower.id());
        User upper = new User(upperTenant, lower.id(), lower.name());
        String client = "case-browser-fixture", scope = "f".repeat(64), repo = "fixture/case";
        db.update(
                "INSERT INTO"
                    + " agent_api_client(client_id,name,environment,enabled,revision,grants_json,scopes_json,max_pending,max_running,requests_per_minute,daily_tokens,max_task_seconds,created_at,updated_at)"
                    + " VALUES(?,?,?,TRUE,1,'[]','[\"reviews:read\"]',10,1,100,10000,30,1,1)",
                client,
                "Fixture",
                "test");
        db.update(
                "INSERT INTO"
                    + " agent_api_business_tenant(client_id,tenant_hash,business_tenant,created_at)"
                    + " VALUES(?,?,?,1)",
                client,
                org.streamagent.domain.access.ApiAccess.hash("engineering"),
                "engineering");
        db.update(
                "INSERT INTO"
                    + " agent_api_business_subject(client_id,tenant_hash,subject_hash,business_subject,created_at)"
                    + " VALUES(?,?,?,?,1)",
                client,
                org.streamagent.domain.access.ApiAccess.hash("engineering"),
                org.streamagent.domain.access.ApiAccess.hash("fixture"),
                "fixture");
        db.update(
                "INSERT INTO"
                    + " agent_review_repository(scope_key,repository,client_id,business_tenant,business_subject,capability_id,capability_version,policy_hash,publication,enabled,resource_source)"
                    + " VALUES(?,?,?,?,?,?,?,?,'advice_only',TRUE,'')",
                scope,
                repo,
                client,
                "engineering",
                "fixture",
                "review",
                "1",
                "c".repeat(64));
        db.update(
                "INSERT INTO agent_review_consumer VALUES(?,'JAVA',?,1,'fixture',1)", repo, scope);
        tx.executeWithoutResult(
                t ->
                        mappings.apply(
                                new BrowserReviewAccess.Mapping(
                                        UUID.randomUUID().toString(),
                                        lower.tenant(),
                                        lower.id(),
                                        1,
                                        scope,
                                        repo,
                                        client,
                                        "engineering",
                                        "fixture",
                                        0,
                                        true,
                                        "fixture-lower-tenant-only"),
                                authorities,
                                audit,
                                actor(lower)));
        db.execute(
                "ALTER TABLE agent_platform_administrator ALTER COLUMN tenant_id"
                        + " VARCHAR_IGNORECASE(128)");
        db.execute(
                "ALTER TABLE agent_browser_repository_grant ALTER COLUMN tenant_id"
                        + " VARCHAR_IGNORECASE(128)");
        try {
            Login l = login(lower), u = login(upper);
            assertEquals(
                    200, request("GET", "/api/admin/console/overview", null, read(l)).statusCode());
            assertEquals(
                    403, request("GET", "/api/admin/console/overview", null, read(u)).statusCode());
            assertEquals(
                    1,
                    JSON.readTree(request("GET", "/api/business/reviews", null, read(l)).body())
                            .path("repositories")
                            .size());
            assertEquals(
                    0,
                    JSON.readTree(request("GET", "/api/business/reviews", null, read(u)).body())
                            .path("repositories")
                            .size());
            assertEquals(
                    403,
                    request(
                                    "GET",
                                    "/api/business/reviews/events?scope="
                                            + scope
                                            + "&repository="
                                            + repo,
                                    null,
                                    read(u))
                            .statusCode());
            assertEquals(
                    "authority_identity_conflict",
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () ->
                                            authorities.apply(
                                                    change(upper, false, authorities.revision()),
                                                    actor(lower),
                                                    false))
                            .code);
            assertTrue(authorities.administrator(lower.tenant(), lower.id()));
            assertEquals(
                    "last_platform_administrator",
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () ->
                                            authorities.apply(
                                                    change(lower, false, authorities.revision()),
                                                    actor(lower),
                                                    false))
                            .code);
            // MySQL's default review-table collation can compare business identities
            // case-insensitively. A canonical identity change must invalidate the old grant.
            db.execute(
                    "ALTER TABLE agent_browser_repository_grant ALTER COLUMN business_tenant"
                            + " VARCHAR_IGNORECASE(128)");
            db.execute(
                    "ALTER TABLE agent_review_repository ALTER COLUMN business_tenant"
                            + " VARCHAR_IGNORECASE(128)");
            db.update(
                    "INSERT INTO"
                        + " agent_api_business_tenant(client_id,tenant_hash,business_tenant,created_at)"
                        + " VALUES(?,?,?,1)",
                    client,
                    org.streamagent.domain.access.ApiAccess.hash("Engineering"),
                    "Engineering");
            db.update(
                    "INSERT INTO"
                        + " agent_api_business_subject(client_id,tenant_hash,subject_hash,business_subject,created_at)"
                        + " VALUES(?,?,?,?,1)",
                    client,
                    org.streamagent.domain.access.ApiAccess.hash("Engineering"),
                    org.streamagent.domain.access.ApiAccess.hash("fixture"),
                    "fixture");
            db.update(
                    "UPDATE agent_review_repository SET business_tenant='Engineering' WHERE"
                            + " scope_key=? AND repository=?",
                    scope,
                    repo);
            assertEquals(
                    0,
                    JSON.readTree(request("GET", "/api/business/reviews", null, read(l)).body())
                            .path("repositories")
                            .size());
            assertEquals(
                    403,
                    request(
                                    "GET",
                                    "/api/business/reviews/events?scope="
                                            + scope
                                            + "&repository="
                                            + repo,
                                    null,
                                    read(l))
                            .statusCode());
        } finally {
            db.update(
                    "UPDATE agent_review_repository SET business_tenant='engineering' WHERE"
                            + " scope_key=? AND repository=?",
                    scope,
                    repo);
            db.execute(
                    "ALTER TABLE agent_browser_repository_grant ALTER COLUMN business_tenant"
                            + " VARCHAR(128)");
            db.execute(
                    "ALTER TABLE agent_review_repository ALTER COLUMN business_tenant"
                            + " VARCHAR(128)");
            db.execute(
                    "ALTER TABLE agent_platform_administrator ALTER COLUMN tenant_id VARCHAR(128)");
            db.execute(
                    "ALTER TABLE agent_browser_repository_grant ALTER COLUMN tenant_id"
                            + " VARCHAR(128)");
        }
    }

    @Test
    void explicitBootstrapRollbackIsMinimalIdempotentAndFencedByLaterChanges() throws Exception {
        User u = user("rollback", false);
        db.update("UPDATE agent_platform_administrator SET enabled=FALSE");
        var c = change(u, true, authorities.revision());
        long applied = authorities.apply(c, "origin-fixture", true);
        Login login = login(u);
        long accountRows = db.queryForObject("SELECT COUNT(*) FROM agent_user_account", Long.class);
        long sessionRows =
                db.queryForObject("SELECT COUNT(*) FROM agent_login_session", Long.class);
        assertEquals(
                applied + 1,
                authorities.rollbackBootstrap(
                        c.operationId(),
                        applied,
                        "fixture-restored-auth-configuration",
                        "origin-fixture"));
        assertEquals(
                applied + 1,
                authorities.rollbackBootstrap(
                        c.operationId(),
                        applied + 1,
                        "fixture-restored-auth-configuration",
                        "origin-fixture"));
        assertEquals(
                403, request("GET", "/api/admin/console/overview", null, read(login)).statusCode());
        assertEquals(
                accountRows,
                db.queryForObject("SELECT COUNT(*) FROM agent_user_account", Long.class));
        assertEquals(
                sessionRows,
                db.queryForObject("SELECT COUNT(*) FROM agent_login_session", Long.class));
        assertEquals(
                200,
                request(
                                "GET",
                                "/api/identity",
                                null,
                                Map.of("Authorization", "Bearer " + login.token()))
                        .statusCode());
        assertThrows(
                UserLogins.Rejected.class,
                () ->
                        authorities.rollbackBootstrap(
                                c.operationId(), applied + 9, "fixture", "origin-fixture"));
    }

    @Test
    void repositoryMappingsFilterBothRolesAndEveryEndpointBeforeBusinessEffects() throws Exception {
        User admin = user("repo-admin", false),
                ordinary = user("repo-ordinary", false),
                other = user("repo-other", false);
        bootstrap(admin);
        Login a = login(admin), o = login(ordinary), x = login(other);
        String client = "fixture-reviews", scope = "b".repeat(64), repo = "fixture/allowed";
        db.update(
                "INSERT INTO"
                    + " agent_api_client(client_id,name,environment,enabled,revision,grants_json,scopes_json,max_pending,max_running,requests_per_minute,daily_tokens,max_task_seconds,created_at,updated_at)"
                    + " VALUES(?,?,?,TRUE,1,'[]','[\"reviews:read\"]',10,1,100,10000,30,1,1)",
                client,
                "Fixture",
                "test");
        db.update(
                "INSERT INTO"
                    + " agent_api_business_tenant(client_id,tenant_hash,business_tenant,created_at)"
                    + " VALUES(?,?,?,1)",
                client,
                org.streamagent.domain.access.ApiAccess.hash("engineering"),
                "engineering");
        db.update(
                "INSERT INTO"
                    + " agent_api_business_subject(client_id,tenant_hash,subject_hash,business_subject,created_at)"
                    + " VALUES(?,?,?,?,1)",
                client,
                org.streamagent.domain.access.ApiAccess.hash("engineering"),
                org.streamagent.domain.access.ApiAccess.hash("fixture"),
                "fixture");
        db.update(
                "INSERT INTO"
                    + " agent_review_repository(scope_key,repository,client_id,business_tenant,business_subject,capability_id,capability_version,policy_hash,publication,enabled,resource_source)"
                    + " VALUES(?,?,?,?,?,?,?,?,'advice_only',TRUE,'')",
                scope,
                repo,
                client,
                "engineering",
                "fixture",
                "review",
                "1",
                "c".repeat(64));
        db.update(
                "INSERT INTO agent_review_consumer VALUES(?,'JAVA',?,1,?,1)",
                repo,
                scope,
                "fixture");
        var mapping =
                new BrowserReviewAccess.Mapping(
                        UUID.randomUUID().toString(),
                        ordinary.tenant(),
                        ordinary.id(),
                        1,
                        scope,
                        repo,
                        client,
                        "engineering",
                        "fixture",
                        0,
                        true,
                        "fixture-recorded-repository-authority");
        assertEquals(false, mappings.plan(mapping, authorities).get("writes"));
        tx.executeWithoutResult(s -> mappings.apply(mapping, authorities, audit, actor(admin)));
        long replayed = tx.execute(s -> mappings.apply(mapping, authorities, audit, actor(admin)));
        assertEquals(1L, replayed);
        assertEquals(
                1,
                JSON.readTree(request("GET", "/api/business/reviews", null, read(o)).body())
                        .path("repositories")
                        .size());
        assertEquals(
                0,
                JSON.readTree(request("GET", "/api/business/reviews", null, read(a)).body())
                        .path("repositories")
                        .size());
        assertEquals(
                0,
                JSON.readTree(request("GET", "/api/business/reviews", null, read(x)).body())
                        .path("repositories")
                        .size());
        String list = "/api/business/reviews/events?scope=" + scope + "&repository=" + repo;
        assertEquals(200, request("GET", list, null, read(o)).statusCode());
        assertEquals(403, request("GET", list, null, read(a)).statusCode());
        assertEquals(403, request("GET", list, null, read(x)).statusCode());
        assertEquals(
                403,
                request("GET", list.replace(scope, "d".repeat(64)), null, read(o)).statusCode());
        for (Login l : List.of(a, x))
            assertEquals(
                    403,
                    request(
                                    "POST",
                                    "/api/business/reviews/intake",
                                    Map.of(
                                            "scope",
                                            scope,
                                            "repository",
                                            repo,
                                            "number",
                                            1,
                                            "kind",
                                            "PR"),
                                    write(l))
                            .statusCode());
        assertEquals(
                503,
                request(
                                "POST",
                                "/api/business/reviews/intake",
                                Map.of(
                                        "scope",
                                        scope,
                                        "repository",
                                        repo,
                                        "number",
                                        1,
                                        "kind",
                                        "PR"),
                                write(o))
                        .statusCode());
        // A publication policy is a security setting: mapping alone is insufficient.
        assertEquals(
                403,
                request(
                                "PUT",
                                "/api/business/reviews/future-policy",
                                Map.of(
                                        "scope",
                                        scope,
                                        "repository",
                                        repo,
                                        "expected_hash",
                                        "x",
                                        "publication",
                                        "gated",
                                        "resource_source",
                                        ""),
                                write(o))
                        .statusCode());
        db.update(
                "INSERT INTO"
                    + " agent_review_event(event_id,scope_key,repository,item_number,kind,head_sha,base_sha,policy_hash,dedup_hash,event_key,source,snapshot_json,state,protocol_version,diagnostic,lease_until,lease_epoch,created_at,updated_at)"
                    + " VALUES('fixture-event',?,?,1,'PR',?,?,?,?,'fixture','NATIVE','{}','DONE',1,'fixture',0,0,1,1)",
                scope,
                repo,
                "a".repeat(40),
                "a".repeat(40),
                "c".repeat(64),
                "e".repeat(64));
        for (Login l : List.of(a, x)) {
            assertEquals(
                    403,
                    request(
                                    "GET",
                                    "/api/business/reviews/events/fixture-event?scope=" + scope,
                                    null,
                                    read(l))
                            .statusCode());
            assertEquals(
                    403,
                    request(
                                    "POST",
                                    "/api/business/reviews/events/fixture-event/advance?scope="
                                            + scope,
                                    Map.of(),
                                    write(l))
                            .statusCode());
            assertEquals(
                    403,
                    request(
                                    "POST",
                                    "/api/business/reviews/events/fixture-event/policy?scope="
                                            + scope,
                                    Map.of(
                                            "expected_revision",
                                            0,
                                            "paused",
                                            true,
                                            "reason",
                                            "fixture"),
                                    write(l))
                            .statusCode());
        }
        assertEquals(
                200,
                request(
                                "POST",
                                "/api/business/reviews/events/fixture-event/policy?scope=" + scope,
                                Map.of(
                                        "expected_revision",
                                        0,
                                        "paused",
                                        true,
                                        "reason",
                                        "fixture pause"),
                                write(o))
                        .statusCode());
        assertEquals(
                0, db.queryForObject("SELECT COUNT(*) FROM agent_review_delivery", Integer.class));
        assertEquals(
                "DONE",
                db.queryForObject(
                        "SELECT state FROM agent_review_event WHERE event_id='fixture-event'",
                        String.class));
        db.update(
                "UPDATE agent_review_repository SET business_subject='changed' WHERE repository=?",
                repo);
        assertEquals(403, request("GET", list, null, read(o)).statusCode());
        db.update(
                "UPDATE agent_review_repository SET business_subject='fixture' WHERE repository=?",
                repo);
        db.update("DELETE FROM agent_api_business_subject WHERE client_id=?", client);
        assertEquals(403, request("GET", list, null, read(o)).statusCode());
    }
    @Test
    void repositoryEnablementRequiresLiveAdministratorAndCsrfAndUsesAuditedExactCas() throws Exception {
        User administrator = user("toggle-admin", false), ordinary = user("toggle-user", false);
        bootstrap(administrator);
        Login a = login(administrator), o = login(ordinary);
        String client = "toggle-client", scope = "d".repeat(64), repo = "fixture/toggle";
        db.update("INSERT INTO agent_api_client(client_id,name,environment,enabled,revision,grants_json,scopes_json,max_pending,max_running,requests_per_minute,daily_tokens,max_task_seconds,created_at,updated_at) VALUES(?,?,?,TRUE,1,'[]','[]',10,1,100,10000,30,1,1)", client, "Fixture", "test");
        db.update("INSERT INTO agent_review_repository(scope_key,repository,client_id,business_tenant,business_subject,capability_id,capability_version,policy_hash,publication,enabled,resource_source) VALUES(?,?,?,?,?,?,?,?,'gated',TRUE,'')", scope, repo, client, "engineering", "fixture", "review", "1", "e".repeat(64));
        var change = new BrowserRepositoryAdministration.Change("toggle-op", scope, repo, client, "engineering", "fixture", true, false, "fixture-approved");
        String path = "/api/admin/console/repository-enablement";
        assertEquals(403, request("POST", path, change, write(o)).statusCode());
        assertEquals(403, request("POST", path, change, Map.of("Cookie", a.cookie(), "Origin", base())).statusCode());
        var wrong = new BrowserRepositoryAdministration.Change("toggle-wrong", scope, repo, client, "Engineering", "fixture", true, false, "fixture-approved");
        assertEquals(409, request("POST", path, wrong, write(a)).statusCode());
        assertEquals(200, request("POST", path, change, write(a)).statusCode());
        assertEquals(200, request("POST", path, change, write(a)).statusCode());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM agent_admin_audit WHERE action_name='review_repository_enabled'", Integer.class));
        assertEquals(Boolean.FALSE, db.queryForObject("SELECT enabled FROM agent_review_repository WHERE scope_key=? AND repository=?", Boolean.class, scope, repo));
        assertEquals("gated", db.queryForObject("SELECT publication FROM agent_review_repository WHERE scope_key=? AND repository=?", String.class, scope, repo));
        var stale = new BrowserRepositoryAdministration.Change("toggle-stale", scope, repo, client, "engineering", "fixture", true, false, "fixture-approved");
        assertEquals(409, request("POST", path, stale, write(a)).statusCode());
    }

}
