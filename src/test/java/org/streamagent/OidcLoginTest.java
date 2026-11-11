package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.*;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.security.CredentialHasher;
import org.streamagent.domain.security.OidcLogin;
import org.streamagent.domain.security.OidcSettings;
import org.streamagent.domain.security.OrganizationAccess;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.domain.security.UserLoginSettings;
import org.streamagent.domain.security.UserLogins;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.stream.Stream;

class OidcLoginTest {
    @ParameterizedTest
    @MethodSource("databases")
    void providerOutageIsTemporaryAndNeverReplaysAConsumedFlowOrRevokesExistingLogin(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var provider = new Provider();
                var s = new Setup(f, provider)) {
            s.bind("alice", "subject-alice");
            var existing =
                    s.logins.password("team", "alice", UserLoginsTest.PASSWORD, "fixture", null);
            var attempt = provider.begin(s.first, "team", null);
            provider.mode = "unavailable";
            var failure = assertThrows(UserLogins.Rejected.class, () -> s.finish(attempt));
            assertEquals(503, failure.status);
            assertEquals("oidc_unavailable", failure.code);
            assertNotNull(s.identity(existing));
            assertEquals(1, provider.exchanges.get());
            assertEquals(
                    401, assertThrows(UserLogins.Rejected.class, () -> s.finish(attempt)).status);
            assertEquals(1, provider.exchanges.get());
            provider.mode = "ok";
            assertNotNull(s.identity(s.token(s.finish(provider.begin(s.first, "team", null)))));
            assertNotNull(s.identity(existing));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void publicKeyServiceOutageRequiresFreshFlowAfterRecoveryWithoutRevokingExistingLogin(
            String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var provider = new Provider();
                var s = new Setup(f, provider)) {
            s.bind("alice", "subject-alice");
            var existing =
                    s.logins.password("team", "alice", UserLoginsTest.PASSWORD, "fixture", null);
            var attempt = provider.begin(s.first, "team", null);
            provider.mode = "jwks-unavailable";
            var failure = assertThrows(UserLogins.Rejected.class, () -> s.finish(attempt));
            assertEquals(503, failure.status);
            assertEquals("oidc_unavailable", failure.code);
            assertTrue(provider.keyReads.get() > 0);
            assertEquals(1, provider.exchanges.get());
            assertNotNull(s.identity(existing));
            assertEquals(
                    401, assertThrows(UserLogins.Rejected.class, () -> s.finish(attempt)).status);
            assertEquals(1, provider.exchanges.get());
            provider.mode = "ok";
            assertNotNull(s.identity(s.token(s.finish(provider.begin(s.first, "team", null)))));
            assertNotNull(s.identity(existing));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void unavailableClassificationNeverAcceptsBadSignaturesOrUnpublishedKeys(String backend)
            throws Exception {
        for (String mode : List.of("wrong-signature", "unknown-key"))
            try (var f = new DurableStoreTest.Fixture(backend);
                    var provider = new Provider();
                    var s = new Setup(f, provider)) {
                s.bind("alice", "subject-alice");
                provider.mode = mode;
                var rejected =
                        assertThrows(
                                UserLogins.Rejected.class,
                                () -> s.finish(provider.begin(s.first, "team", null)));
                assertEquals(401, rejected.status);
                assertEquals(
                        0,
                        f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_login_session", Integer.class));
            }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void passwordAndSsoShareAccountLoginCapacity(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var provider = new Provider();
                var s = new Setup(f, provider, 2)) {
            s.bind("alice", "subject-alice");
            var password =
                    s.logins.password("team", "alice", UserLoginsTest.PASSWORD, "fixture", null);
            var cookie = s.finish(provider.begin(s.first, "team", null));
            var token = s.token(cookie);
            var attempt = provider.begin(s.first, "team", null);
            var rejected = assertThrows(UserLogins.Rejected.class, () -> s.finish(attempt));
            assertEquals(429, rejected.status);
            assertEquals("login_session_limit", rejected.code);
            assertNotNull(s.identity(password));
            assertNotNull(s.identity(token));
            assertEquals(
                    2,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_login_session WHERE revoked=0",
                            Integer.class));
            s.logins.revokeSession(
                    password.cookie(),
                    (String) password.body().get("csrfToken"),
                    (String) password.body().get("accountKey"),
                    s.logins.cookie(cookie.cookie()).id());
            assertNotNull(s.identity(s.token(s.finish(provider.begin(s.first, "team", null)))));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void organizationLifecycleRequiresFreshSsoAfterReenable(String backend) throws Exception {
        for (boolean wholeOrganization : List.of(false, true))
            try (var f = new DurableStoreTest.Fixture(backend);
                    var provider = new Provider();
                    var s = new Setup(f, provider)) {
                var account = s.bind("alice", "subject-alice");
                var cookie = s.finish(provider.begin(s.first, "team", null));
                var token = s.token(cookie);
                var orgs = s.base.organization.org;
                if (wholeOrganization) {
                    var org = orgs.organization("team");
                    var disabled =
                            orgs.update(
                                    new OrganizationAccess.Organization(
                                            "team", org.revision(), org.name(), true, false, 0),
                                    "admin");
                    orgs.update(
                            new OrganizationAccess.Organization(
                                    "team", disabled.revision(), org.name(), true, true, 0),
                            "admin");
                } else {
                    var member = orgs.member("team", account.userId());
                    var disabled =
                            orgs.updateMember(
                                    "team",
                                    new OrganizationAccess.Member(
                                            member.userId(),
                                            member.revision(),
                                            member.displayName(),
                                            false,
                                            member.roleIds(),
                                            0),
                                    "admin");
                    orgs.updateMember(
                            "team",
                            new OrganizationAccess.Member(
                                    member.userId(),
                                    disabled.revision(),
                                    member.displayName(),
                                    true,
                                    member.roleIds(),
                                    0),
                            "admin");
                }
                assertThrows(
                        org.streamagent.infrastructure.persistence.DurableStore.ProtocolException
                                .class,
                        () -> s.identity(token));
                assertEquals(
                        401, assertThrows(UserLogins.Rejected.class, () -> s.token(cookie)).status);
                assertNotNull(s.identity(s.token(s.finish(provider.begin(s.first, "team", null)))));
            }
    }

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static final ObjectMapper JSON = new ObjectMapper();

    static Map<String, String> form(String value) {
        var result = new HashMap<String, String>();
        for (String part : value.split("&")) {
            String[] pair = part.split("=", 2);
            result.put(
                    URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                    pair.length == 2 ? URLDecoder.decode(pair[1], StandardCharsets.UTF_8) : "");
        }
        return result;
    }

    record Attempt(String state, String browser, String code, Map<String, String> parameters) {}

    static final class Provider implements AutoCloseable {
        final HttpServer server;
        final String origin;
        final AtomicReference<RSAKey> key = new AtomicReference<>();
        final RSAKey rogue = new RSAKeyGenerator(2048).keyID("untrusted").generate();
        final Map<String, Map<String, String>> codes = new ConcurrentHashMap<>();
        final Map<String, Object> claims = new ConcurrentHashMap<>();
        final AtomicInteger exchanges = new AtomicInteger(), keyReads = new AtomicInteger();
        volatile CountDownLatch exchangeEntered, exchangeRelease;
        volatile String mode = "ok";
        volatile boolean publicClient;
        volatile Map<String, String> lastForm;
        volatile String lastIdToken;

        Provider() throws Exception {
            key.set(new RSAKeyGenerator(2048).keyID("first").generate());
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            origin = "http://127.0.0.1:" + server.getAddress().getPort();
            server.createContext(
                    "/jwks",
                    exchange -> {
                        keyReads.incrementAndGet();
                        if (mode.equals("jwks-unavailable")) {
                            exchange.sendResponseHeaders(503, -1);
                            exchange.close();
                            return;
                        }
                        byte[] body =
                                new JWKSet(key.get().toPublicJWK())
                                        .toString()
                                        .getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, body.length);
                        exchange.getResponseBody().write(body);
                        exchange.close();
                    });
            server.createContext(
                    "/token",
                    exchange -> {
                        try {
                            exchanges.incrementAndGet();
                            lastForm =
                                    form(
                                            new String(
                                                    exchange.getRequestBody().readAllBytes(),
                                                    StandardCharsets.UTF_8));
                            var original = codes.remove(lastForm.get("code"));
                            String challenge =
                                    Base64.getUrlEncoder()
                                            .withoutPadding()
                                            .encodeToString(
                                                    MessageDigest.getInstance("SHA-256")
                                                            .digest(
                                                                    lastForm.getOrDefault(
                                                                                    "code_verifier",
                                                                                    "")
                                                                            .getBytes(
                                                                                    StandardCharsets
                                                                                            .US_ASCII)));
                            boolean valid =
                                    original != null
                                            && challenge.equals(original.get("code_challenge"))
                                            && lastForm.get("redirect_uri")
                                                    .equals(original.get("redirect_uri"))
                                            && "authorization_code"
                                                    .equals(lastForm.get("grant_type"))
                                            && Objects.equals(
                                                    publicClient
                                                            ? null
                                                            : "Basic Y2xpZW50OnNlY3JldA==",
                                                    exchange.getRequestHeaders()
                                                            .getFirst("Authorization"));
                            byte[] body;
                            if (!valid) {
                                exchange.sendResponseHeaders(400, -1);
                                exchange.close();
                                return;
                            }
                            if (exchangeEntered != null) {
                                exchangeEntered.countDown();
                                if (!exchangeRelease.await(5, TimeUnit.SECONDS))
                                    throw new IllegalStateException("fixture exchange timeout");
                            }
                            if (mode.equals("unavailable")) {
                                exchange.sendResponseHeaders(503, -1);
                                exchange.close();
                                return;
                            }
                            if (mode.equals("redirect")) {
                                exchange.getResponseHeaders().set("Location", origin + "/jwks");
                                exchange.sendResponseHeaders(302, -1);
                                exchange.close();
                                return;
                            }
                            if (mode.equals("oversized"))
                                body = "x".repeat(65537).getBytes(StandardCharsets.UTF_8);
                            else {
                                var builder =
                                        new JWTClaimsSet.Builder()
                                                .issuer(origin)
                                                .audience("client")
                                                .subject("subject-alice")
                                                .issueTime(new Date())
                                                .expirationTime(
                                                        new Date(
                                                                System.currentTimeMillis() + 60000))
                                                .claim("nonce", original.get("nonce"));
                                claims.forEach(builder::claim);
                                if (mode.equals("unsigned"))
                                    lastIdToken = new PlainJWT(builder.build()).serialize();
                                else {
                                    var jwt =
                                            new SignedJWT(
                                                    new JWSHeader.Builder(JWSAlgorithm.RS256)
                                                            .keyID(
                                                                    mode.equals("unknown-key")
                                                                            ? "missing"
                                                                            : key.get().getKeyID())
                                                            .build(),
                                                    builder.build());
                                    jwt.sign(
                                            new RSASSASigner(
                                                    mode.equals("wrong-signature")
                                                            ? rogue
                                                            : key.get()));
                                    lastIdToken = jwt.serialize();
                                }
                                body =
                                        JSON.writeValueAsBytes(
                                                Map.of(
                                                        "id_token",
                                                        lastIdToken,
                                                        "access_token",
                                                        "provider-access-secret",
                                                        "token_type",
                                                        "Bearer"));
                            }
                            exchange.getResponseHeaders().set("Content-Type", "application/json");
                            exchange.sendResponseHeaders(200, body.length);
                            exchange.getResponseBody().write(body);
                        } catch (Exception ex) {
                            exchange.sendResponseHeaders(500, -1);
                        } finally {
                            exchange.close();
                        }
                    });
            server.start();
        }

        OidcSettings settings() {
            return new OidcSettings(
                    true,
                    origin,
                    origin + "/authorize",
                    origin + "/token",
                    origin + "/jwks",
                    "client",
                    publicClient ? "" : "secret",
                    publicClient ? "none" : "client_secret_basic");
        }

        Attempt begin(OidcLogin login, String tenant, String expected) {
            var start = login.start(tenant, expected, "fixture-address");
            var p = form(URI.create(start.authorizationUrl()).getRawQuery());
            String code = UUID.randomUUID().toString();
            codes.put(code, p);
            assertEquals("code", p.get("response_type"));
            assertEquals("query", p.get("response_mode"));
            assertEquals("S256", p.get("code_challenge_method"));
            assertEquals("openid", p.get("scope"));
            return new Attempt(p.get("state"), start.cookie(), code, p);
        }

        public void close() {
            server.stop(0);
        }
    }

    static final class Setup implements AutoCloseable {
        final UserLoginsTest.Setup base;
        final UserLogins logins;
        final OidcLogin first, second;
        final OidcSettings settings;

        Setup(DurableStoreTest.Fixture f, Provider provider) throws Exception {
            this(f, provider, 32);
        }

        Setup(DurableStoreTest.Fixture f, Provider provider, int maxActiveSessions)
                throws Exception {
            base = new UserLoginsTest.Setup(f);
            settings = provider.settings();
            var s = base.organization.base;
            var loginSettings =
                    new UserLoginSettings(
                            true,
                            false,
                            "http://127.0.0.1:8080",
                            30000,
                            60000,
                            4,
                            12,
                            120,
                            64,
                            maxActiveSessions);
            logins =
                    new UserLogins(
                            f.db,
                            f.store,
                            s.governance,
                            base.organization.org,
                            s.policy,
                            s.audit,
                            new CredentialHasher(loginSettings),
                            loginSettings,
                            s.json);
            ReflectionTestUtils.setField(logins, "oidc", settings);
            logins.validateOidc();
            var beans = new StaticListableBeanFactory();
            beans.addBean("logins", logins);
            ReflectionTestUtils.setField(
                    s.security, "logins", beans.getBeanProvider(UserLogins.class));
            first = new OidcLogin(settings, logins, f.db, f.store, JSON);
            second = new OidcLogin(settings, logins, f.db, f.store, JSON);
        }

        UserLogins.Account bind(String name, String subject) {
            var account =
                    logins.create(
                            "team",
                            new UserLogins.Created(
                                    name, name, UserLoginsTest.PASSWORD, false, Set.of("member")),
                            "admin");
            logins.updateOidcBinding(
                    "team",
                    account.userId(),
                    new UserLogins.OidcBindingUpdate(account.revision(), subject),
                    "admin");
            return logins.account("team", account.userId());
        }

        UserLogins.Issued finish(Attempt a) {
            return second.complete(a.state(), a.browser(), a.code(), null, false);
        }

        UserLogins.Issued token(UserLogins.Issued cookie) {
            return logins.token(cookie.cookie(), logins.cookie(cookie.cookie()).csrf(), null);
        }

        SessionSecurity.Identity identity(UserLogins.Issued issued) {
            return base.organization.base.security.currentIdentity(
                    "Bearer " + issued.body().get("accessToken"));
        }

        public void close() {
            first.close();
            second.close();
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void ssoUsesPkceAndSharedSingleUseStateAndSharesAnExplicitlyBoundAccountWithPasswordLogin(
            String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var provider = new Provider();
                var s = new Setup(f, provider)) {
            var account = s.bind("alice", "subject-alice");
            var a = provider.begin(s.first, "team", null);
            assertEquals(
                    401,
                    assertThrows(
                                    UserLogins.Rejected.class,
                                    () ->
                                            s.second.complete(
                                                    a.state(),
                                                    "x".repeat(43),
                                                    a.code(),
                                                    null,
                                                    false))
                            .status);
            assertEquals(0, provider.exchanges.get());
            var cookie = s.finish(a);
            assertTrue(cookie.body().isEmpty());
            var token = s.token(cookie);
            assertEquals(account.userId(), s.identity(token).user());
            var local =
                    s.logins.password("team", "alice", UserLoginsTest.PASSWORD, "fixture", null);
            assertEquals(local.body().get("accountKey"), token.body().get("accountKey"));
            assertEquals(401, assertThrows(UserLogins.Rejected.class, () -> s.finish(a)).status);
            assertEquals(1, provider.exchanges.get());
            assertFalse(
                    f.db.queryForList("SELECT * FROM agent_login_session")
                            .toString()
                            .contains(cookie.cookie()));
            assertFalse(
                    f.db.queryForList("SELECT * FROM agent_oidc_flow")
                            .toString()
                            .contains(a.state()));
            assertEquals(
                    0, f.db.queryForObject("SELECT COUNT(*) FROM agent_oidc_flow", Integer.class));
            assertFalse(
                    f.db.queryForList("SELECT * FROM agent_admin_audit")
                            .toString()
                            .contains("subject-alice"));
            var c = f.store.create("oidc_shared", s.identity(token));
            var binding = f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            var run =
                    f.store.accept(
                            binding, DurableStoreTest.command(1, "sso task"), s.identity(token));
            assertTrue(
                    s.logins.logout(
                            cookie.cookie(),
                            "Bearer " + token.body().get("accessToken"),
                            s.logins.cookie(cookie.cookie()).csrf()));
            assertEquals("CANCELLED", f.store.run(run.runId()).status());
            assertFalse(f.store.owns(binding));
            assertThrows(Exception.class, () -> s.identity(token));
            assertNotNull(s.identity(local));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void rejectedClaimsAndMissingBindingsNeverEnrollOrAuthorizeUsersAndConsumeTheFlow(
            String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var provider = new Provider();
                var s = new Setup(f, provider)) {
            s.bind("alice", "subject-alice");
            for (var invalid :
                    List.<Map<String, Object>>of(
                            Map.of("nonce", "wrong"),
                            Map.of("iss", "https://foreign.example"),
                            Map.of("aud", List.of("another-client")),
                            Map.of("aud", List.of("client", "untrusted")),
                            Map.of("azp", "wrong"),
                            Map.of("exp", System.currentTimeMillis() / 1000 - 1),
                            Map.of("iat", System.currentTimeMillis() / 1000 + 300),
                            Map.of("sub", "unbound-subject", "email", "alice"),
                            Map.of("at_hash", "wrong"),
                            Map.of("c_hash", "wrong"))) {
                provider.claims.clear();
                provider.claims.putAll(invalid);
                var a = provider.begin(s.first, "team", null);
                assertEquals(
                        401, assertThrows(UserLogins.Rejected.class, () -> s.finish(a)).status);
                assertThrows(UserLogins.Rejected.class, () -> s.finish(a));
            }
            provider.claims.clear();
            assertThrows(
                    UserLogins.Rejected.class,
                    () -> s.finish(provider.begin(s.first, "foreign-tenant", null)));
            assertEquals(
                    1,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_user_account", Integer.class));
            assertEquals(
                    0,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_login_session", Integer.class));
            var expired = provider.begin(s.first, "team", null);
            f.db.update("UPDATE agent_oidc_flow SET expires_at=0");
            assertThrows(UserLogins.Rejected.class, () -> s.finish(expired));
            var mixed = provider.begin(s.first, "team", null);
            assertThrows(
                    UserLogins.Rejected.class,
                    () ->
                            s.first.complete(
                                    mixed.state(),
                                    mixed.browser(),
                                    mixed.code(),
                                    "https://other.example",
                                    false));
            provider.mode = "oversized";
            assertThrows(
                    UserLogins.Rejected.class,
                    () -> s.finish(provider.begin(s.first, "team", null)));
            provider.mode = "redirect";
            assertThrows(
                    UserLogins.Rejected.class,
                    () -> s.finish(provider.begin(s.first, "team", null)));
            provider.mode = "unsigned";
            assertThrows(
                    UserLogins.Rejected.class,
                    () -> s.finish(provider.begin(s.first, "team", null)));
            provider.mode = "wrong-signature";
            assertThrows(
                    UserLogins.Rejected.class,
                    () -> s.finish(provider.begin(s.first, "team", null)));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void publicClientsStillUsePkceAndDisablingTheProviderRejectsItsExistingApplicationTokens(
            String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var provider = new Provider()) {
            provider.publicClient = true;
            try (var s = new Setup(f, provider)) {
                s.bind("alice", "subject-alice");
                var token = s.token(s.finish(provider.begin(s.first, "team", null)));
                assertNotNull(s.identity(token));
                var old = s.settings;
                ReflectionTestUtils.setField(
                        s.logins,
                        "oidc",
                        new OidcSettings(
                                false,
                                old.issuer(),
                                old.authorizationUri(),
                                old.tokenUri(),
                                old.jwkSetUri(),
                                old.clientId(),
                                "",
                                "none"));
                assertThrows(Exception.class, () -> s.identity(token));
                var password =
                        s.logins.password(
                                "team", "alice", UserLoginsTest.PASSWORD, "fixture", null);
                assertNotNull(s.identity(password));
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentGatewaysRedeemAFlowOnceAndAuditFailureRollsBackAnIdentityRebind(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var provider = new Provider();
                var s = new Setup(f, provider)) {
            var account = s.bind("alice", "subject-alice");
            var a = provider.begin(s.first, "team", null);
            var gate = new CountDownLatch(1);
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                var results = new ArrayList<Future<Boolean>>();
                for (var gateway : List.of(s.first, s.second))
                    results.add(
                            pool.submit(
                                    () -> {
                                        gate.await();
                                        try {
                                            gateway.complete(
                                                    a.state(), a.browser(), a.code(), null, false);
                                            return true;
                                        } catch (UserLogins.Rejected ex) {
                                            return false;
                                        }
                                    }));
                gate.countDown();
                int successes = 0;
                for (var result : results) if (result.get(10, TimeUnit.SECONDS)) successes++;
                assertEquals(1, successes);
            }
            assertEquals(1, provider.exchanges.get());
            var token = s.token(s.finish(provider.begin(s.first, "team", null)));
            var before = s.logins.oidcBinding("team", account.userId());
            f.db.execute("DROP TABLE agent_admin_audit");
            assertThrows(
                    org.springframework.dao.DataAccessException.class,
                    () ->
                            s.logins.updateOidcBinding(
                                    "team",
                                    account.userId(),
                                    new UserLogins.OidcBindingUpdate(
                                            before.revision(), "replacement-subject"),
                                    "admin"));
            assertEquals(before, s.logins.oidcBinding("team", account.userId()));
            assertNotNull(s.identity(token));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void v16PasswordSessionsAndTokensSurviveOidcMigrationWithoutBeingConvertedToFederatedIdentity(
            String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            org.flywaydb.core.Flyway.configure()
                    .dataSource(f.db.getDataSource())
                    .cleanDisabled(false)
                    .load()
                    .clean();
            org.flywaydb.core.Flyway.configure()
                    .dataSource(f.db.getDataSource())
                    .target("16")
                    .load()
                    .migrate();
            f.legacyOutput(true);
            var s = new UserLoginsTest.Setup(f);
            var account = s.create("alice", false);
            String session = UUID.randomUUID().toString(),
                    cookie = "c".repeat(43),
                    token = "sa_" + "t".repeat(43),
                    csrf = "s".repeat(43);
            long at = f.store.now();
            f.db.update(
                    "INSERT INTO"
                        + " agent_login_session(session_id,cookie_hash,csrf_token,tenant_id,user_id,password_revision,revoked,expires_at,created_at)"
                        + " VALUES(?,?,?,?,?,1,0,?,?)",
                    session,
                    hash(cookie),
                    csrf,
                    "team",
                    account.userId(),
                    at + 60000,
                    at);
            f.db.update(
                    "INSERT INTO"
                        + " agent_login_token(token_hash,session_id,permissions_json,expires_at,created_at)"
                        + " VALUES(?,?,?,?,?)",
                    hash(token),
                    session,
                    JSON.writeValueAsString(UserAccessPolicyTest.FULL),
                    at + 30000,
                    at);
            org.flywaydb.core.Flyway.configure().dataSource(f.db.getDataSource()).load().migrate();
            f.legacyOutput(false);
            assertEquals(
                    "password",
                    f.db.queryForObject(
                            "SELECT auth_source FROM agent_login_session WHERE session_id=?",
                            String.class,
                            session));
            assertEquals(account.userId(), s.logins.identity(token).user());
            assertEquals(session, s.logins.cookie(cookie).id());
            assertNotNull(s.logins.token(cookie, csrf, null).body().get("accessToken"));
        }
    }

    static String hash(String value) throws Exception {
        return HexFormat.of()
                .formatHex(
                        MessageDigest.getInstance("SHA-256")
                                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    @ParameterizedTest
    @MethodSource("databases")
    void unbindingOrDisablingDuringAnIdTokenExchangeCannotCreateANewLogin(String backend)
            throws Exception {
        for (boolean unbind : new boolean[] {true, false}) {
            try (var f = new DurableStoreTest.Fixture(backend);
                    var provider = new Provider();
                    var s = new Setup(f, provider);
                    var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                var account = s.bind("alice", "subject-alice");
                var existing = s.token(s.finish(provider.begin(s.first, "team", null)));
                long sessions =
                        f.db.queryForObject("SELECT COUNT(*) FROM agent_login_session", Long.class);
                var attempt = provider.begin(s.first, "team", null);
                provider.exchangeEntered = new CountDownLatch(1);
                provider.exchangeRelease = new CountDownLatch(1);
                var pending = pool.submit(() -> s.finish(attempt));
                try {
                    assertTrue(provider.exchangeEntered.await(3, TimeUnit.SECONDS));
                    if (unbind)
                        s.logins.updateOidcBinding(
                                "team",
                                account.userId(),
                                new UserLogins.OidcBindingUpdate(account.revision(), ""),
                                "admin");
                    else
                        s.logins.update(
                                "team",
                                account.userId(),
                                account.revision(),
                                "Disabled during exchange",
                                false,
                                "admin");
                } finally {
                    provider.exchangeRelease.countDown();
                }
                var failure =
                        assertThrows(
                                ExecutionException.class, () -> pending.get(10, TimeUnit.SECONDS));
                assertInstanceOf(UserLogins.Rejected.class, failure.getCause());
                assertEquals(
                        sessions,
                        f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_login_session", Long.class));
                assertThrows(
                        org.streamagent.infrastructure.persistence.DurableStore.ProtocolException
                                .class,
                        () -> s.identity(existing));
                assertThrows(UserLogins.Rejected.class, () -> s.finish(attempt));
                assertEquals(
                        2,
                        provider.exchanges.get(),
                        "the consumed flow must not exchange another code on retry");
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void bindingChangesAreVersionedRevokeOldSessionsAndDoNotResurrectThemWhenRebound(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var provider = new Provider();
                var s = new Setup(f, provider)) {
            var a = s.bind("alice", "subject-alice");
            var b = s.bind("bob", "subject-bob");
            assertThrows(
                    UserLogins.Conflict.class,
                    () ->
                            s.logins.updateOidcBinding(
                                    "team",
                                    b.userId(),
                                    new UserLogins.OidcBindingUpdate(b.revision(), "subject-alice"),
                                    "admin"));
            assertThrows(
                    UserLogins.Conflict.class,
                    () ->
                            s.logins.updateOidcBinding(
                                    "team",
                                    a.userId(),
                                    new UserLogins.OidcBindingUpdate(1, "other"),
                                    "admin"));
            var cookie = s.finish(provider.begin(s.first, "team", null));
            var token = s.token(cookie);
            assertThrows(
                    UserLogins.Rejected.class,
                    () -> s.finish(provider.begin(s.first, "team", "a".repeat(64))));
            s.logins.updateOidcBinding(
                    "team",
                    a.userId(),
                    new UserLogins.OidcBindingUpdate(a.revision(), ""),
                    "admin");
            assertThrows(Exception.class, () -> s.identity(token));
            var next = s.logins.account("team", a.userId());
            s.logins.updateOidcBinding(
                    "team",
                    a.userId(),
                    new UserLogins.OidcBindingUpdate(next.revision(), "subject-alice"),
                    "admin");
            assertThrows(Exception.class, () -> s.identity(token));
            assertNotNull(s.identity(s.token(s.finish(provider.begin(s.first, "team", null)))));
            provider.key.set(new RSAKeyGenerator(2048).keyID("rotated").generate());
            assertNotNull(s.identity(s.token(s.finish(provider.begin(s.first, "team", null)))));
            assertTrue(provider.keyReads.get() >= 2);
            s.logins.update(
                    "team",
                    a.userId(),
                    s.logins.account("team", a.userId()).revision(),
                    "disabled",
                    false,
                    "admin");
            assertThrows(
                    UserLogins.Rejected.class,
                    () -> s.finish(provider.begin(s.first, "team", null)));
        }
    }

    @Test
    void configurationRejectsInsecureEndpointsAndNeverPrintsClientSecret() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new OidcSettings(
                                true,
                                "http://idp.example",
                                "https://idp.example/auth",
                                "https://idp.example/token",
                                "https://idp.example/keys",
                                "client",
                                "secret",
                                "client_secret_basic"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new OidcSettings(
                                true,
                                "https://idp.example",
                                "https://user:pass@idp.example/auth",
                                "https://idp.example/token",
                                "https://idp.example/keys",
                                "client",
                                "secret",
                                "client_secret_basic"));
        assertFalse(
                new OidcSettings(
                                true,
                                "https://idp.example",
                                "https://idp.example/auth",
                                "https://idp.example/token",
                                "https://idp.example/keys",
                                "client",
                                "test-sensitive-credential",
                                "client_secret_basic")
                        .toString()
                        .contains("test-sensitive-credential"));
    }
}
