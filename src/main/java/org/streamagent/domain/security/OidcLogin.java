package org.streamagent.domain.security;

import com.fasterxml.jackson.databind.*;
import com.nimbusds.jose.*;
import com.nimbusds.jose.jwk.source.RemoteJWKSet;
import com.nimbusds.jose.proc.*;
import com.nimbusds.jose.util.Resource;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.infrastructure.http.BoundedHttp;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Semaphore;

/** Authorization Code + S256 PKCE. All provider locations come from deployment configuration. */
@Service
@EnabledRole("gateway")
public class OidcLogin {
    public static final long FLOW_TTL_MS = 600000;

    public record Started(String authorizationUrl, String cookie) {
        @Override
        public String toString() {
            return "Started[redacted]";
        }
    }

    private record Flow(
            String tenant,
            String provider,
            String expected,
            String nonce,
            String verifier,
            long created,
            long epoch) {
        @Override
        public String toString() {
            return "Flow[redacted]";
        }
    }

    private final OidcSettings settings;
    private final UserLogins logins;
    private final JdbcTemplate db;
    private final DurableStore store;
    private final ObjectMapper json;
    private final HttpClient http =
            HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(3))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
    private final Semaphore exchanges = new Semaphore(8);
    private final DefaultJWTProcessor<SecurityContext> verifier;
    private final DefaultJWTProcessor<SecurityContext> logoutVerifier;

    @org.springframework.beans.factory.annotation.Value(
            "${agent.oidc.backchannel-logout-enabled:false}")
    private boolean backchannelEnabled;

    public OidcLogin(
            OidcSettings settings,
            UserLogins logins,
            JdbcTemplate db,
            DurableStore store,
            ObjectMapper json)
            throws Exception {
        this.settings = settings;
        this.logins = logins;
        this.db = db;
        this.store = store;
        this.json = json;
        if (settings.enabled() && (!logins.enabled() || logins.settings().publicOrigin().isEmpty()))
            throw new IllegalArgumentException(
                    "OIDC requires user login and explicit public origin");
        if (!settings.enabled()) {
            verifier = null;
            logoutVerifier = null;
            return;
        }
        verifier = new DefaultJWTProcessor<>();
        var keys =
                new RemoteJWKSet<SecurityContext>(
                        URI.create(settings.jwkSetUri()).toURL(),
                        url -> {
                            if (!url.toString().equals(settings.jwkSetUri()))
                                throw new java.io.IOException("invalid key endpoint");
                            try {
                                var response =
                                        BoundedHttp.send(
                                                http,
                                                HttpRequest.newBuilder(url.toURI())
                                                        .timeout(Duration.ofSeconds(5))
                                                        .GET()
                                                        .build(),
                                                5000,
                                                131072);
                                if (response.statusCode() != 200)
                                    throw new java.io.IOException("key service unavailable");
                                return new Resource(
                                        new String(response.body(), StandardCharsets.UTF_8),
                                        "application/json");
                            } catch (Exception ex) {
                                throw new java.io.IOException("key service unavailable");
                            }
                        });
        verifier.setJWSKeySelector(new JWSVerificationKeySelector<>(JWSAlgorithm.RS256, keys));
        logoutVerifier = new DefaultJWTProcessor<>();
        logoutVerifier.setJWSKeySelector(
                new JWSVerificationKeySelector<>(JWSAlgorithm.RS256, keys));
        logoutVerifier.setJWSTypeVerifier(
                new DefaultJOSEObjectTypeVerifier<>(
                        new HashSet<>(
                                Arrays.asList(
                                        null,
                                        JOSEObjectType.JWT,
                                        new JOSEObjectType("logout+jwt")))));
    }

    @jakarta.annotation.PostConstruct
    void validateLifecycle() {
        if (backchannelEnabled && !settings.enabled())
            throw new IllegalArgumentException("backchannel logout requires OIDC");
    }

    public Started start(String tenant, String expected, String address) {
        available();
        if (expected != null && !expected.isEmpty() && !expected.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("invalid expected account");
        logins.oidcStartThrottle(tenant, address);
        String state = UserLogins.random(),
                browser = UserLogins.random(),
                nonce = UserLogins.random(),
                pkce = UserLogins.random();
        long at = store.now();
        db.update(
                "INSERT INTO"
                    + " agent_oidc_flow(state_hash,browser_hash,tenant_id,provider_key,configuration_key,expected_account_key,nonce_hash,code_verifier,created_at,expires_at,login_epoch)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                UserLogins.hash(state),
                UserLogins.hash(browser),
                tenant,
                settings.providerKey(),
                settings.configurationKey(logins.settings().publicOrigin()),
                expected,
                UserLogins.hash(nonce),
                pkce,
                at,
                at + FLOW_TTL_MS,
                logins.oidcLoginEpoch(tenant));
        String url =
                settings.authorizationUri()
                        + "?response_type=code&response_mode=query&scope=openid&client_id="
                        + encode(settings.clientId())
                        + "&redirect_uri="
                        + encode(callback())
                        + "&state="
                        + encode(state)
                        + "&nonce="
                        + encode(nonce)
                        + "&code_challenge_method=S256&code_challenge="
                        + s256(pkce);
        return new Started(url, browser);
    }

    public UserLogins.Issued complete(
            String state, String browser, String code, String issuer, boolean error) {
        available();
        var flow = consume(state, browser);
        if (error
                || code == null
                || code.isBlank()
                || code.length() > 4096
                || code.codePoints().anyMatch(Character::isISOControl)
                || issuer != null && !issuer.equals(settings.issuer())) throw rejected();
        if (!exchanges.tryAcquire()) throw new UserLogins.Rejected(503, "login_busy");
        try {
            String form =
                    "grant_type=authorization_code&code="
                            + encode(code)
                            + "&redirect_uri="
                            + encode(callback())
                            + "&client_id="
                            + encode(settings.clientId())
                            + "&code_verifier="
                            + encode(flow.verifier());
            var request =
                    HttpRequest.newBuilder(URI.create(settings.tokenUri()))
                            .timeout(Duration.ofSeconds(5))
                            .header("Content-Type", "application/x-www-form-urlencoded")
                            .header("Accept", "application/json");
            if (settings.clientAuthentication().equals("client_secret_basic"))
                request.header(
                        "Authorization",
                        "Basic "
                                + Base64.getEncoder()
                                        .encodeToString(
                                                (encode(settings.clientId())
                                                                + ":"
                                                                + encode(settings.clientSecret()))
                                                        .getBytes(StandardCharsets.UTF_8)));
            HttpResponse<byte[]> response;
            try {
                response =
                        BoundedHttp.send(
                                http,
                                request.POST(HttpRequest.BodyPublishers.ofString(form)).build(),
                                5000,
                                65536);
            } catch (java.io.IOException | InterruptedException failure) {
                throw unavailable();
            }
            if (response.statusCode() == 429 || response.statusCode() >= 500) throw unavailable();
            if (response.statusCode() != 200) throw rejected();
            JsonNode body = json.readTree(response.body());
            if (body == null
                    || !body.path("id_token").isTextual()
                    || body.path("id_token").asText().length() > 32768
                    || !body.path("access_token").isTextual()
                    || body.path("access_token").asText().isEmpty()
                    || !"Bearer".equalsIgnoreCase(body.path("token_type").asText()))
                throw rejected();
            var claims = verifier.process(body.path("id_token").asText(), null);
            long at = store.now();
            if (!settings.issuer().equals(claims.getIssuer())
                    || !List.of(settings.clientId()).equals(claims.getAudience())
                    || claims.getExpirationTime() == null
                    || claims.getExpirationTime().getTime() <= at
                    || claims.getIssueTime() == null
                    || claims.getIssueTime().getTime() > at + 30000
                    || claims.getIssueTime().getTime() < flow.created() - 60000
                    || claims.getNotBeforeTime() != null
                            && claims.getNotBeforeTime().getTime() > at + 30000
                    || claims.getClaim("azp") != null
                            && !settings.clientId().equals(claims.getStringClaim("azp"))
                    || !equal(
                            flow.nonce(),
                            UserLogins.hash(
                                    Objects.requireNonNull(claims.getStringClaim("nonce")))))
                throw rejected();
            if (claims.getClaim("at_hash") != null
                    && !equal(
                            halfHash(body.path("access_token").asText()),
                            claims.getStringClaim("at_hash"))) throw rejected();
            if (claims.getClaim("c_hash") != null
                    && !equal(halfHash(code), claims.getStringClaim("c_hash"))) throw rejected();
            String sid = claims.getStringClaim("sid");
            if (sid != null) UserLogins.validateSubject(sid);
            return logins.oidc(
                    flow.tenant(),
                    claims.getSubject(),
                    flow.provider(),
                    flow.expected(),
                    sid,
                    claims.getIssueTime().getTime(),
                    Math.min(flow.created() + FLOW_TTL_MS, claims.getExpirationTime().getTime()),
                    flow.epoch());
        } catch (UserLogins.Rejected ex) {
            if (ex.code.equals("login_session_limit") || ex.status >= 500) throw ex;
            throw rejected();
        } catch (com.nimbusds.jose.KeySourceException failure) {
            throw unavailable();
        } catch (org.springframework.jdbc.CannotGetJdbcConnectionException
                | org.springframework.transaction.CannotCreateTransactionException failure) {
            throw unavailable();
        } catch (Exception ex) {
            throw rejected();
        } finally {
            exchanges.release();
        }
    }

    private record Logout(String subject, String sid, String jti, long issuedAt, long expiration) {
        @Override
        public String toString() {
            return "Logout[redacted]";
        }
    }

    public boolean backchannelLogout(String token) {
        available();
        if (!backchannelEnabled) throw new UserLogins.Rejected(404, "oidc_logout_disabled");
        if (token == null || token.length() > 32768)
            throw new UserLogins.Rejected(400, "invalid_logout_token");
        if (!exchanges.tryAcquire()) throw new UserLogins.Rejected(503, "login_busy");
        try {
            final Logout logout;
            try {
                var claims = logoutVerifier.process(token, null);
                long at = store.now();
                String subject = claims.getSubject(),
                        sid = claims.getStringClaim("sid"),
                        jti = claims.getJWTID();
                var events = claims.getJSONObjectClaim("events");
                if (!settings.issuer().equals(claims.getIssuer())
                        || !claims.getAudience().contains(settings.clientId())
                        || claims.getIssueTime() == null
                        || claims.getIssueTime().getTime() < at - 300000
                        || claims.getIssueTime().getTime() > at + 30000
                        || claims.getExpirationTime() == null
                        || claims.getExpirationTime().getTime() <= at
                        || claims.getExpirationTime().before(claims.getIssueTime())
                        || claims.getClaims().containsKey("nonce")
                        || subject == null && sid == null
                        || events == null
                        || !(events.get("http://schemas.openid.net/event/backchannel-logout")
                                instanceof Map<?, ?>))
                    throw new UserLogins.Rejected(400, "invalid_logout_token");
                if (subject != null) UserLogins.validateSubject(subject);
                if (sid != null) UserLogins.validateSubject(sid);
                UserLogins.validateSubject(jti);
                logout =
                        new Logout(
                                subject,
                                sid,
                                jti,
                                claims.getIssueTime().getTime(),
                                claims.getExpirationTime().getTime());
            } catch (UserLogins.Rejected failure) {
                throw failure;
            } catch (com.nimbusds.jose.KeySourceException failure) {
                throw unavailable();
            } catch (org.springframework.dao.DataAccessException
                    | org.springframework.transaction.CannotCreateTransactionException failure) {
                throw unavailable();
            } catch (Exception failure) {
                throw new UserLogins.Rejected(400, "invalid_logout_token");
            }
            try {
                return logins.backchannelLogout(
                        settings.providerKey(),
                        logout.subject(),
                        logout.sid(),
                        logout.jti(),
                        logout.issuedAt(),
                        logout.expiration());
            } catch (UserLogins.Rejected failure) {
                throw failure;
            } catch (RuntimeException failure) {
                throw unavailable();
            }
        } finally {
            exchanges.release();
        }
    }

    private Flow consume(String state, String browser) {
        if (state == null
                || browser == null
                || !state.matches("[A-Za-z0-9_-]{43}")
                || !browser.matches("[A-Za-z0-9_-]{43}")) throw rejected();
        return store.transaction(
                () -> {
                    var rows =
                            db.queryForList(
                                    "SELECT * FROM agent_oidc_flow WHERE state_hash=? FOR UPDATE",
                                    UserLogins.hash(state));
                    if (rows.isEmpty()) throw rejected();
                    var row = rows.getFirst();
                    if (!equal((String) row.get("browser_hash"), UserLogins.hash(browser))
                            || ((Number) row.get("expires_at")).longValue() <= store.now()
                            || !settings.configurationKey(logins.settings().publicOrigin())
                                    .equals(row.get("configuration_key"))) throw rejected();
                    db.update(
                            "DELETE FROM agent_oidc_flow WHERE state_hash=?",
                            UserLogins.hash(state));
                    return new Flow(
                            (String) row.get("tenant_id"),
                            (String) row.get("provider_key"),
                            (String) row.get("expected_account_key"),
                            (String) row.get("nonce_hash"),
                            (String) row.get("code_verifier"),
                            ((Number) row.get("created_at")).longValue(),
                            ((Number) row.get("login_epoch")).longValue());
                });
    }

    private String callback() {
        return logins.settings().publicOrigin() + "/api/login/oidc/callback";
    }

    private void available() {
        if (!settings.enabled() || !logins.enabled())
            throw new UserLogins.Rejected(404, "oidc_disabled");
    }

    private static UserLogins.Rejected unavailable() {
        return new UserLogins.Rejected(503, "oidc_unavailable");
    }

    private static UserLogins.Rejected rejected() {
        return new UserLogins.Rejected(401, "oidc_login_failed");
    }

    static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static boolean equal(String a, String b) {
        return a != null
                && b != null
                && MessageDigest.isEqual(
                        a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] digest(String value) {
        try {
            return MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    static String s256(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest(value));
    }

    private static String halfHash(String value) {
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(Arrays.copyOf(digest(value), 16));
    }

    @jakarta.annotation.PreDestroy
    public void close() {
        http.close();
    }
}
