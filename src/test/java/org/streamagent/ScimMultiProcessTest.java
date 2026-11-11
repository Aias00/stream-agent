package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.streamagent.domain.security.ScimProtocol;

import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Packaged JVMs use independent pools, HTTP listeners, OIDC verifiers and session services. */
@EnabledIfEnvironmentVariable(named = "MYSQL_TEST_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "AGENT_SCIM_TEST_JAR", matches = ".+")
class ScimMultiProcessTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final HttpClient HTTP =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    static String secret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static int port() throws Exception {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    static HttpResponse<String> request(
            int port, String method, String path, Object body, Map<String, String> headers)
            throws Exception {
        var request =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(15));
        headers.forEach(request::header);
        if (body != null) request.header("Content-Type", "application/scim+json");
        request.method(
                method,
                body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    static Map<String, Object> user(String name) {
        return Map.of(
                "schemas",
                List.of(ScimProtocol.USER, ScimProtocol.OIDC),
                "userName",
                name,
                "displayName",
                name,
                "active",
                true,
                ScimProtocol.OIDC,
                Map.of("subject", "subject-" + name));
    }

    static final class Cluster implements AutoCloseable {
        final Map<String, Process> nodes = new LinkedHashMap<>();
        final Map<String, Integer> ports = new HashMap<>();
        final DurableStoreTest.Fixture fixture;
        final OidcLoginTest.Provider provider;
        final Path directory, jar, scimConfig;
        final String digest,
                primary = secret(),
                rotation = secret(),
                other = secret(),
                lifecycle = secret(),
                origin;

        Cluster(DurableStoreTest.Fixture fixture, OidcLoginTest.Provider provider)
                throws Exception {
            this.fixture = fixture;
            this.provider = provider;
            Path source = Path.of(System.getenv("AGENT_SCIM_TEST_JAR")).toAbsolutePath();
            assertTrue(Files.isRegularFile(source));
            byte[] artifact = Files.readAllBytes(source);
            digest =
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(artifact));
            Files.createDirectories(Path.of("target", "scim-process-logs"));
            directory =
                    Files.createTempDirectory(
                            Path.of("target", "scim-process-logs"),
                            "cluster-",
                            PosixFilePermissions.asFileAttribute(
                                    PosixFilePermissions.fromString("rwx------")));
            jar = directory.resolve("application.jar");
            Files.createFile(
                    jar,
                    PosixFilePermissions.asFileAttribute(
                            PosixFilePermissions.fromString("rw-------")));
            Files.write(jar, artifact);
            Files.setPosixFilePermissions(jar, PosixFilePermissions.fromString("r--------"));
            scimConfig = directory.resolve("scim.yml");
            Files.createFile(
                    scimConfig,
                    PosixFilePermissions.asFileAttribute(
                            PosixFilePermissions.fromString("rw-------")));
            var tenants =
                    List.of(
                            Map.of(
                                    "id",
                                    "team",
                                    "token-hashes",
                                    List.of(
                                            OidcLoginTest.hash(primary),
                                            OidcLoginTest.hash(rotation)),
                                    "role-ids",
                                    List.of("member")),
                            Map.of(
                                    "id",
                                    "other",
                                    "token-hashes",
                                    List.of(OidcLoginTest.hash(other)),
                                    "role-ids",
                                    List.of("member")),
                            Map.of(
                                    "id",
                                    "lifecycle",
                                    "token-hashes",
                                    List.of(OidcLoginTest.hash(lifecycle)),
                                    "role-ids",
                                    List.of("member")));
            Files.writeString(
                    scimConfig,
                    new org.yaml.snakeyaml.Yaml()
                            .dump(
                                    Map.of(
                                            "agent",
                                            Map.of(
                                                    "scim",
                                                    Map.of(
                                                            "enabled",
                                                            true,
                                                            "mutation-requests-per-minute",
                                                            5,
                                                            "tenants",
                                                            tenants)))));
            Files.setPosixFilePermissions(scimConfig, PosixFilePermissions.fromString("r--------"));
            ports.put("a", port());
            do {
                ports.put("b", port());
            } while (ports.get("a").equals(ports.get("b")));
            origin = "http://127.0.0.1:" + ports.get("a");
        }

        int start(String name) throws Exception {
            int port = ports.get(name);
            var settings = provider.settings();
            var source =
                    (org.springframework.jdbc.datasource.DriverManagerDataSource)
                            fixture.db.getDataSource();
            var properties = new HashMap<String, Object>();
            properties.put("server.port", port);
            properties.put("server.address", "127.0.0.1");
            properties.put("agent.grpc.port", 0);
            properties.put("agent.deployment.role", "all");
            properties.put("spring.datasource.url", source.getUrl());
            properties.put("spring.datasource.username", source.getUsername());
            properties.put("spring.datasource.password", source.getPassword());
            properties.put("spring.datasource.hikari.maximum-pool-size", 4);
            properties.put("spring.datasource.hikari.minimum-idle", 1);
            properties.put("agent.auth.enabled", true);
            properties.put("agent.auth.jwt-secret", "");
            properties.put("agent.auth.jwk-set-uri", "");
            properties.put("agent.auth.issuer", "");
            properties.put("agent.auth.audience", "");
            properties.put("agent.login.enabled", true);
            properties.put("agent.login.public-origin", origin);
            properties.put("agent.login.cookie-secure", false);
            properties.put("agent.oidc.enabled", true);
            properties.put("agent.oidc.issuer", settings.issuer());
            properties.put("agent.oidc.authorization-uri", settings.authorizationUri());
            properties.put("agent.oidc.token-uri", settings.tokenUri());
            properties.put("agent.oidc.jwk-set-uri", settings.jwkSetUri());
            properties.put("agent.oidc.client-id", settings.clientId());
            properties.put("agent.oidc.client-secret", settings.clientSecret());
            properties.put("agent.organization.require-managed", true);
            properties.put("agent.models.mode", "fake");
            properties.put("agent.kafka.enabled", false);
            properties.put("agent.redis.enabled", false);
            properties.put("agent.worker.drain-ms", 0);
            properties.put(
                    "agent.output.blob-dir",
                    directory.resolve("audio").toAbsolutePath().toString());
            properties.put("logging.level.root", "WARN");
            var builder =
                    new ProcessBuilder(
                                    Path.of(System.getProperty("java.home"), "bin", "java")
                                            .toString(),
                                    "-Xmx192m",
                                    "-jar",
                                    jar.toString())
                            .redirectErrorStream(true)
                            .redirectOutput(
                                    ProcessBuilder.Redirect.appendTo(
                                            directory.resolve(name + ".log").toFile()));
            builder.environment()
                    .put("SPRING_APPLICATION_JSON", JSON.writeValueAsString(properties));
            builder.environment()
                    .put(
                            "SPRING_CONFIG_ADDITIONAL_LOCATION",
                            scimConfig.toAbsolutePath().toUri().toString());
            var process = builder.start();
            nodes.put(name, process);
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
            while (System.nanoTime() < end) {
                assertTrue(
                        process.isAlive(),
                        "child exited; inspect private log " + directory.resolve(name + ".log"));
                try {
                    if (request(port, "GET", "/actuator/health/readiness", null, Map.of())
                                    .statusCode()
                            == 200) return port;
                } catch (java.io.IOException ignored) {
                }
                Thread.sleep(100);
            }
            throw new AssertionError(
                    "child readiness timeout; inspect private log "
                            + directory.resolve(name + ".log"));
        }

        void stop(String name) throws Exception {
            var process = nodes.get(name);
            if (process != null && process.isAlive()) {
                process.destroy();
                if (!process.waitFor(15, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    assertTrue(process.waitFor(5, TimeUnit.SECONDS));
                }
            }
            nodes.remove(name);
        }

        public void close() throws Exception {
            var processes = new ArrayList<>(nodes.values());
            nodes.clear();
            for (var process : processes) if (process.isAlive()) process.destroyForcibly();
            for (var process : processes) assertTrue(process.waitFor(5, TimeUnit.SECONDS));
            Files.deleteIfExists(jar);
            Files.deleteIfExists(scimConfig);
        }

        HttpResponse<String> scim(
                int port,
                String tenant,
                String key,
                String method,
                String suffix,
                Object body,
                String version)
                throws Exception {
            var headers = new HashMap<String, String>();
            headers.put("Authorization", "Bearer " + key);
            if (version != null) headers.put("If-Match", version);
            return request(port, method, "/api/scim/v2/" + tenant + suffix, body, headers);
        }

        String login(int start, int callback, int token) throws Exception {
            var started =
                    request(
                            start,
                            "POST",
                            "/api/login/oidc/start",
                            Map.of("tenant", "lifecycle"),
                            Map.of("Origin", origin));
            assertEquals(200, started.statusCode());
            String cookie =
                    started.headers().allValues("set-cookie").stream()
                            .filter(v -> v.startsWith("stream_oidc_flow="))
                            .findFirst()
                            .orElseThrow()
                            .split(";", 2)[0];
            var parameters =
                    OidcLoginTest.form(
                            URI.create(
                                            JSON.readTree(started.body())
                                                    .path("authorizationUrl")
                                                    .asText())
                                    .getRawQuery());
            String code = UUID.randomUUID().toString();
            provider.codes.put(code, parameters);
            var completed =
                    request(
                            callback,
                            "GET",
                            "/api/login/oidc/callback?state="
                                    + parameters.get("state")
                                    + "&code="
                                    + code,
                            null,
                            Map.of("Cookie", cookie));
            assertEquals(303, completed.statusCode());
            assertEquals("/", completed.headers().firstValue("location").orElseThrow());
            String login =
                    completed.headers().allValues("set-cookie").stream()
                            .filter(v -> v.startsWith("stream_user_login="))
                            .findFirst()
                            .orElseThrow()
                            .split(";", 2)[0];
            var session =
                    request(token, "GET", "/api/login/session", null, Map.of("Cookie", login));
            assertEquals(200, session.statusCode());
            assertTrue(JSON.readTree(session.body()).path("authenticated").asBoolean());
            var issued =
                    request(
                            token,
                            "POST",
                            "/api/login/token",
                            Map.of(),
                            Map.of(
                                    "Cookie",
                                    login,
                                    "Origin",
                                    origin,
                                    "X-CSRF-Token",
                                    JSON.readTree(session.body()).path("csrfToken").asText()));
            assertEquals(200, issued.statusCode());
            return "Bearer " + JSON.readTree(issued.body()).path("accessToken").asText();
        }
    }

    @Test
    @Timeout(240)
    void packagedProcessesShareBudgetAcrossRestartAndFenceLiveSessionsAcrossNodes()
            throws Exception {
        try (var fixture = new DurableStoreTest.Fixture(System.getenv("MYSQL_TEST_URL"));
                var provider = new OidcLoginTest.Provider();
                var cluster = new Cluster(fixture, provider);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var setup = new UserLoginsTest.Setup(fixture);
            for (String tenant : List.of("other", "lifecycle")) {
                setup.organization.organization(tenant, true);
                setup.organization.role(tenant, "member", UserAccessPolicyTest.FULL, null);
            }
            // Commit notifications wake Workers independently of poll-ms. Hold the tenant's
            // only execution slot so the lifecycle task remains genuinely queued on both nodes.
            setup.organization.member("lifecycle", "capacity-holder", "member");
            var owner = setup.organization.base.identity("lifecycle", "capacity-holder");
            setup.organization.base.governance.updateResources(
                    "lifecycle",
                    new org.streamagent.domain.security.TenantGovernance.Resources(256, 1),
                    "scim-fixture");
            var held = fixture.store.create("scim-capacity-holder", owner);
            var binding = setup.organization.base.attach(held);
            assertNotNull(
                    fixture.store.claim(
                            fixture.store
                                    .accept(
                                            binding,
                                            DurableStoreTest.command(1, "hold execution capacity"),
                                            owner)
                                    .runId(),
                            "scim-fixture",
                            600000));
            int a = cluster.start("a"), b = cluster.start("b");
            assertNotEquals(cluster.nodes.get("a").pid(), cluster.nodes.get("b").pid());
            var gate = new CountDownLatch(1);
            var results = new ArrayList<Future<Integer>>();
            for (int i = 0; i < 12; i++) {
                int index = i, node = i % 2 == 0 ? a : b;
                results.add(
                        threads.submit(
                                () -> {
                                    gate.await();
                                    return cluster.scim(
                                                    node,
                                                    "team",
                                                    cluster.primary,
                                                    "POST",
                                                    "/Users",
                                                    user("user" + index),
                                                    null)
                                            .statusCode();
                                }));
            }
            gate.countDown();
            int accepted = 0, limited = 0;
            for (var result : results) {
                int status = result.get(20, TimeUnit.SECONDS);
                if (status == 201) accepted++;
                else {
                    assertEquals(429, status);
                    limited++;
                }
            }
            assertEquals(5, accepted);
            assertEquals(7, limited);
            assertEquals(
                    5,
                    fixture.db.queryForObject(
                            "SELECT scim_mutation_attempts FROM agent_tenant_policy WHERE"
                                    + " tenant_id='team'",
                            Integer.class));
            assertEquals(
                    5,
                    fixture.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_scim_user WHERE tenant_id='team'",
                            Integer.class));
            assertEquals(
                    429,
                    cluster.scim(
                                    b,
                                    "team",
                                    cluster.rotation,
                                    "POST",
                                    "/Users",
                                    user("rotated"),
                                    null)
                            .statusCode());
            assertEquals(
                    201,
                    cluster.scim(
                                    b,
                                    "other",
                                    cluster.other,
                                    "POST",
                                    "/Users",
                                    user("other-user"),
                                    null)
                            .statusCode());
            assertEquals(
                    401,
                    cluster.scim(a, "other", cluster.primary, "GET", "/Users", null, null)
                            .statusCode());
            var persisted =
                    fixture.db.queryForMap(
                            "SELECT scim_mutation_window,scim_mutation_attempts FROM"
                                    + " agent_tenant_policy WHERE tenant_id='team'");
            cluster.stop("a");
            a = cluster.start("a");
            assertEquals(
                    persisted,
                    fixture.db.queryForMap(
                            "SELECT scim_mutation_window,scim_mutation_attempts FROM"
                                    + " agent_tenant_policy WHERE tenant_id='team'"));
            assertTrue(
                    fixture.store.now()
                                    - ((Number) persisted.get("scim_mutation_window")).longValue()
                            < 60000,
                    "test restart exceeded the admission window");
            assertEquals(
                    429,
                    cluster.scim(
                                    a,
                                    "team",
                                    cluster.primary,
                                    "POST",
                                    "/Users",
                                    user("after-restart"),
                                    null)
                            .statusCode());
            assertEquals(
                    5,
                    fixture.db.queryForObject(
                            "SELECT scim_mutation_attempts FROM agent_tenant_policy WHERE"
                                    + " tenant_id='team'",
                            Integer.class));
            var alice =
                    cluster.scim(
                            a,
                            "lifecycle",
                            cluster.lifecycle,
                            "POST",
                            "/Users",
                            user("alice"),
                            null);
            assertEquals(201, alice.statusCode());
            String id = JSON.readTree(alice.body()).path("id").asText();
            String bearer = cluster.login(a, b, a);
            for (int node : List.of(a, b))
                assertEquals(
                        200,
                        request(node, "GET", "/api/identity", null, Map.of("Authorization", bearer))
                                .statusCode());
            var created =
                    request(
                            b,
                            "POST",
                            "/api/sessions",
                            Map.of("client_stream_id", "scim-two-jvm"),
                            Map.of("Authorization", bearer));
            assertEquals(200, created.statusCode());
            var credentials = (ObjectNode) JSON.readTree(created.body());
            credentials.put("identity_token", bearer);
            String session = credentials.path("session_id").asText();
            long revokedMs;
            int closeCode;
            try (var peer = new WirePeer("http://127.0.0.1:" + b, credentials, 0)) {
                peer.text("queued task before remote SCIM disable");
                var ack = peer.acks.poll(5, TimeUnit.SECONDS);
                assertNotNull(ack);
                String run = ack.path("run_id").asText();
                assertEquals("CREATED", fixture.store.run(run).status());
                long
                        epoch =
                                fixture.db.queryForObject(
                                        "SELECT connection_epoch FROM agent_session WHERE"
                                                + " session_id=?",
                                        Long.class,
                                        session),
                        started = System.nanoTime();
                assertEquals(
                        200,
                        cluster.scim(
                                        a,
                                        "lifecycle",
                                        cluster.lifecycle,
                                        "PATCH",
                                        "/Users/" + id,
                                        Map.of(
                                                "schemas",
                                                List.of(ScimProtocol.PATCH),
                                                "Operations",
                                                List.of(
                                                        Map.of(
                                                                "op", "replace", "path", "active",
                                                                "value", false))),
                                        "W/\"1\"")
                                .statusCode());
                for (int node : List.of(a, b))
                    assertEquals(
                            401,
                            request(
                                            node,
                                            "GET",
                                            "/api/identity",
                                            null,
                                            Map.of("Authorization", bearer))
                                    .statusCode());
                assertEquals("CANCELLED", fixture.store.run(run).status());
                assertTrue(
                        fixture.db.queryForObject(
                                        "SELECT connection_epoch FROM agent_session WHERE"
                                                + " session_id=?",
                                        Long.class,
                                        session)
                                > epoch);
                closeCode = peer.closed.get(10, TimeUnit.SECONDS);
                assertEquals(4401, closeCode);
                revokedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            }
            assertEquals(
                    200,
                    cluster.scim(
                                    b,
                                    "lifecycle",
                                    cluster.lifecycle,
                                    "PATCH",
                                    "/Users/" + id,
                                    Map.of(
                                            "schemas",
                                            List.of(ScimProtocol.PATCH),
                                            "Operations",
                                            List.of(
                                                    Map.of(
                                                            "op", "replace", "path", "active",
                                                            "value", true))),
                                    "W/\"2\"")
                            .statusCode());
            for (int node : List.of(a, b))
                assertEquals(
                        401,
                        request(node, "GET", "/api/identity", null, Map.of("Authorization", bearer))
                                .statusCode());
            String fresh = cluster.login(b, a, b);
            for (int node : List.of(a, b))
                assertEquals(
                        200,
                        request(node, "GET", "/api/identity", null, Map.of("Authorization", fresh))
                                .statusCode());
            var report =
                    JSON.createObjectNode()
                            .put("jarSha256", cluster.digest)
                            .put("processes", 2)
                            .put("scimConfigurationSource", "additional-yaml")
                            .put("concurrentWrites", 12)
                            .put("accepted", accepted)
                            .put("limited", limited)
                            .put("restartPreservedBudget", true)
                            .put("crossNodeOidc", true)
                            .put("oldLoginRevokedOnBothNodes", true)
                            .put("queuedRunCancelled", true)
                            .put("websocketCloseCode", closeCode)
                            .put("disableToWebsocketCloseMs", revokedMs)
                            .put("freshLoginAfterReenable", true);
            Files.writeString(
                    cluster.directory.resolve("result.json"),
                    JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report));
            System.out.println("SCIM_MULTI_PROCESS_RESULT " + JSON.writeValueAsString(report));
        }
    }
}
