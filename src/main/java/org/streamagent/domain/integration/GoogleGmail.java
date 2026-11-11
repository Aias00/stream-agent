package org.streamagent.domain.integration;

import com.fasterxml.jackson.databind.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.security.UserLogins;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

import javax.crypto.*;
import javax.crypto.spec.*;

/** User-owned Gmail authorization; credentials never enter model context. */
@Component
public final class GoogleGmail {
    static final String SCOPE = "https://www.googleapis.com/auth/gmail.compose";
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(GoogleGmail.class);
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final HttpClient http =
            HttpClient.newBuilder()
                    .connectTimeout(java.time.Duration.ofSeconds(10))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();

    @Value("${agent.google.client-id:}")
    private String clientId = "";

    @Value("${agent.google.client-secret:}")
    private String secret = "";

    @Value("${agent.google.encryption-key:}")
    private String encryptionKey = "";

    @Value("${agent.google.redirect-uris:}")
    private String redirects = "";

    public GoogleGmail(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    public static final class Failure extends RuntimeException {
        public final int status;
        public final String code;

        public Failure(int status, String code) {
            super(code);
            this.status = status;
            this.code = code;
        }
    }

    public boolean enabled() {
        return !clientId.isBlank()
                && !secret.isBlank()
                && !encryptionKey.isBlank()
                && !redirects.isBlank();
    }

    @jakarta.annotation.PostConstruct
    void validate() {
        if (enabled()) {
            key();
            for (String u : redirects.split(",")) {
                var uri = URI.create(u.strip());
                if (uri.getHost() == null
                        || uri.getQuery() != null
                        || uri.getFragment() != null
                        || uri.getUserInfo() != null
                        || !uri.getPath().equals("/api/login/google/callback")
                        || !("https".equals(uri.getScheme())
                                || "http".equals(uri.getScheme())
                                        && Set.of("localhost", "127.0.0.1")
                                                .contains(uri.getHost())))
                    throw new IllegalArgumentException("invalid Google callback");
            }
        }
    }

    private void available() {
        if (!enabled()) throw new Failure(503, "gmail_not_configured");
    }

    private byte[] key() {
        try {
            byte[] key = Base64.getDecoder().decode(encryptionKey);
            if (key.length != 32) throw new IllegalArgumentException();
            return key;
        } catch (Exception ex) {
            throw new IllegalArgumentException("invalid Google encryption key");
        }
    }

    static String random() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    static String hash(String s) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    String crypt(String value, String owner, boolean encrypt) {
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            byte[] nonce = new byte[12], data;
            if (encrypt) {
                new SecureRandom().nextBytes(nonce);
                data = value.getBytes(StandardCharsets.UTF_8);
            } else {
                byte[] all = Base64.getDecoder().decode(value);
                nonce = Arrays.copyOf(all, 12);
                data = Arrays.copyOfRange(all, 12, all.length);
            }
            cipher.init(
                    encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE,
                    new SecretKeySpec(key(), "AES"),
                    new GCMParameterSpec(128, nonce));
            cipher.updateAAD(owner.getBytes(StandardCharsets.UTF_8));
            byte[] result = cipher.doFinal(data);
            if (!encrypt) return new String(result, StandardCharsets.UTF_8);
            byte[] all = new byte[12 + result.length];
            System.arraycopy(nonce, 0, all, 0, 12);
            System.arraycopy(result, 0, all, 12, result.length);
            return Base64.getEncoder().encodeToString(all);
        } catch (Exception ex) {
            throw new Failure(503, "gmail_credentials_unavailable");
        }
    }

    static String owner(UserLogins.LoginSession s) {
        return s.tenant() + "\n" + s.user();
    }

    public Map<String, Object> status(UserLogins.LoginSession s) {
        return Map.of(
                "enabled",
                enabled(),
                "connected",
                enabled()
                        && db.queryForObject(
                                        "SELECT COUNT(*) FROM agent_google_connection WHERE"
                                                + " tenant_id=? AND user_id=?",
                                        Integer.class,
                                        s.tenant(),
                                        s.user())
                                > 0,
                "recentDrafts",
                db.query(
                        "SELECT status,created_at FROM agent_google_draft WHERE tenant_id=? AND"
                                + " user_id=? ORDER BY created_at DESC LIMIT 10",
                        (r, n) -> Map.of("status", r.getString(1), "createdAt", r.getLong(2)),
                        s.tenant(),
                        s.user()));
    }

    public String start(UserLogins.LoginSession s, String redirect) {
        return start(s, redirect, false);
    }

    public String start(UserLogins.LoginSession s, String redirect, boolean aliases) {
        available();
        if (Arrays.stream(redirects.split(",")).map(String::strip).noneMatch(redirect::equals))
            throw new Failure(400, "gmail_callback_not_registered");
        long now = System.currentTimeMillis();
        db.update("DELETE FROM agent_google_flow WHERE expires_at<? OR consumed=1", now);
        if (db.queryForObject(
                        "SELECT COUNT(*) FROM agent_google_flow WHERE session_id=?",
                        Integer.class,
                        s.id())
                >= 8) throw new Failure(429, "gmail_authorization_busy");
        String state = random(), verifier = random();
        db.update(
                "INSERT INTO"
                    + " agent_google_flow(state_hash,session_id,tenant_id,user_id,verifier_cipher,redirect_uri,expires_at)"
                    + " VALUES(?,?,?,?,?,?,?)",
                hash(state),
                s.id(),
                s.tenant(),
                s.user(),
                crypt(verifier, owner(s), true),
                redirect,
                now + 600000);
        String challenge =
                Base64.getUrlEncoder()
                        .withoutPadding()
                        .encodeToString(HexFormat.of().parseHex(hash(verifier)));
        return "https://accounts.google.com/o/oauth2/v2/auth?"
                + form(
                        Map.of(
                                "client_id",
                                clientId,
                                "redirect_uri",
                                redirect,
                                "response_type",
                                "code",
                                "scope",
                                aliases
                                        ? SCOPE
                                                + " https://www.googleapis.com/auth/gmail.settings.basic"
                                        : SCOPE,
                                "state",
                                state,
                                "code_challenge",
                                challenge,
                                "code_challenge_method",
                                "S256",
                                "access_type",
                                "offline",
                                "prompt",
                                "consent"));
    }

    public void complete(UserLogins.LoginSession s, String state, String code) {
        available();
        if (state == null || state.length() > 128 || code == null || code.length() > 4096)
            throw new Failure(400, "gmail_authorization_failed");
        var rows =
                db.queryForList(
                        "SELECT * FROM agent_google_flow WHERE state_hash=? AND session_id=? AND"
                                + " tenant_id=? AND user_id=? AND consumed=0 AND expires_at>?",
                        hash(state),
                        s.id(),
                        s.tenant(),
                        s.user(),
                        System.currentTimeMillis());
        if (rows.size() != 1) throw new Failure(400, "gmail_authorization_expired");
        var row = rows.getFirst();
        if (db.update(
                        "UPDATE agent_google_flow SET consumed=1 WHERE state_hash=? AND consumed=0",
                        hash(state))
                != 1) throw new Failure(409, "gmail_authorization_used");
        // JdbcTemplate map lookup is case-insensitive for supported H2/MySQL drivers.
        var token =
                token(
                        Map.of(
                                "grant_type",
                                "authorization_code",
                                "code",
                                code,
                                "redirect_uri",
                                row.get("redirect_uri").toString(),
                                "code_verifier",
                                crypt(row.get("verifier_cipher").toString(), owner(s), false)));
        if (!Arrays.asList(token.path("scope").asText().split(" ")).contains(SCOPE)
                || token.path("refresh_token").asText().isBlank())
            throw new Failure(400, "gmail_permission_required");
        String encrypted = crypt(token.path("refresh_token").asText(), owner(s), true);
        new org.springframework.transaction.support.TransactionTemplate(
                        new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                                Objects.requireNonNull(db.getDataSource())))
                .executeWithoutResult(
                        tx -> {
                            db.update(
                                    "DELETE FROM agent_google_connection WHERE tenant_id=? AND"
                                            + " user_id=?",
                                    s.tenant(),
                                    s.user());
                            db.update(
                                    "INSERT INTO agent_google_connection VALUES(?,?,?,?)",
                                    s.tenant(),
                                    s.user(),
                                    encrypted,
                                    System.currentTimeMillis());
                        });
    }

    String connection(UserLogins.LoginSession s) {
        available();
        var rows =
                db.queryForList(
                        "SELECT token_cipher FROM agent_google_connection WHERE tenant_id=? AND"
                                + " user_id=?",
                        s.tenant(),
                        s.user());
        if (rows.isEmpty()) throw new Failure(409, "gmail_not_connected");
        return rows.getFirst().get("token_cipher").toString();
    }

    String access(UserLogins.LoginSession s, String connection) {
        var value =
                token(
                        Map.of(
                                "grant_type",
                                "refresh_token",
                                "refresh_token",
                                crypt(connection, owner(s), false)));
        String access = value.path("access_token").asText();
        if (access.isBlank()) throw new Failure(502, "gmail_authorization_failed");
        return access;
    }

    HttpClient transport() {
        return http;
    }

    private JsonNode token(Map<String, String> values) {
        var all = new LinkedHashMap<>(values);
        all.put("client_id", clientId);
        all.put("client_secret", secret);
        return send(
                "https://oauth2.googleapis.com/token",
                "application/x-www-form-urlencoded",
                form(all),
                null);
    }

    public void disconnect(UserLogins.LoginSession s) {
        db.update(
                "DELETE FROM agent_google_connection WHERE tenant_id=? AND user_id=?",
                s.tenant(),
                s.user());
        db.update(
                "DELETE FROM agent_google_flow WHERE tenant_id=? AND user_id=?",
                s.tenant(),
                s.user());
    }

    /** Explicit read-only connectivity check; never creates or exposes draft content. */
    public Map<String, Object> check(UserLogins.LoginSession s) {
        available();
        var rows =
                db.queryForList(
                        "SELECT token_cipher FROM agent_google_connection WHERE tenant_id=? AND"
                                + " user_id=?",
                        s.tenant(),
                        s.user());
        if (rows.isEmpty()) throw new Failure(409, "gmail_not_connected");
        String refresh = crypt(rows.getFirst().get("token_cipher").toString(), owner(s), false);
        var access = token(Map.of("grant_type", "refresh_token", "refresh_token", refresh));
        try {
            var request =
                    HttpRequest.newBuilder(
                                    URI.create(
                                            "https://gmail.googleapis.com/gmail/v1/users/me/drafts?maxResults=1&fields=resultSizeEstimate"))
                            .timeout(java.time.Duration.ofSeconds(30))
                            .header(
                                    "Authorization",
                                    "Bearer " + access.path("access_token").asText())
                            .GET()
                            .build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var in = response.body()) {
                byte[] raw = in.readNBytes(131073);
                var reasons = new TreeSet<String>();
                if (response.statusCode() != 200 && raw.length <= 131072) {
                    try {
                        var error = json.readTree(raw).path("error");
                        for (var e : error.path("errors")) {
                            String reason = e.path("reason").asText();
                            if (reason.matches("[A-Za-z_]{1,80}")) reasons.add(reason);
                        }
                        for (var d : error.path("details")) {
                            String reason = d.path("reason").asText();
                            if (reason.matches("[A-Za-z_]{1,80}")) reasons.add(reason);
                        }
                    } catch (Exception ignored) {
                    }
                }
                return Map.of(
                        "reachable",
                        true,
                        "upstreamStatus",
                        response.statusCode(),
                        "reasons",
                        reasons);
            }
        } catch (Exception failure) {
            throw new Failure(502, "gmail_upstream_unavailable");
        }
    }

    static String encodedSubject(String subject) {
        var words = new ArrayList<String>();
        var chunk = new StringBuilder();
        for (int point : subject.codePoints().toArray()) {
            String next = new String(Character.toChars(point));
            if ((chunk.toString() + next).getBytes(StandardCharsets.UTF_8).length > 42) {
                words.add(
                        "=?UTF-8?B?"
                                + Base64.getEncoder()
                                        .encodeToString(
                                                chunk.toString().getBytes(StandardCharsets.UTF_8))
                                + "?=");
                chunk.setLength(0);
            }
            chunk.append(next);
        }
        if (!chunk.isEmpty())
            words.add(
                    "=?UTF-8?B?"
                            + Base64.getEncoder()
                                    .encodeToString(
                                            chunk.toString().getBytes(StandardCharsets.UTF_8))
                            + "?=");
        return String.join("\r\n ", words);
    }

    public Map<String, String> draft(
            UserLogins.LoginSession s, String operation, String subject, String body) {
        available();
        if (operation == null
                || !operation.matches("[A-Za-z0-9_-]{16,64}")
                || subject == null
                || subject.isBlank()
                || subject.length() > 998
                || subject.codePoints().anyMatch(c -> c < 32 || c == 127)
                || body == null
                || body.isBlank()
                || body.length() > 1000000) throw new Failure(400, "invalid_gmail_draft");
        String fingerprint = hash(subject + "\n" + body);
        var previous =
                db.queryForList(
                        "SELECT * FROM agent_google_draft WHERE tenant_id=? AND user_id=? AND"
                                + " operation_id=?",
                        s.tenant(),
                        s.user(),
                        operation);
        if (!previous.isEmpty()) {
            var p = previous.getFirst();
            if (!fingerprint.equals(p.get("request_hash")))
                throw new Failure(409, "gmail_operation_conflict");
            if ("DONE".equals(p.get("status")))
                return Map.of("draftId", p.get("draft_id").toString());
            throw new Failure(409, "gmail_draft_outcome_unknown");
        }
        if (db.queryForObject(
                        "SELECT COUNT(*) FROM agent_google_draft WHERE tenant_id=? AND user_id=?",
                        Integer.class,
                        s.tenant(),
                        s.user())
                >= 4096) throw new Failure(429, "gmail_draft_storage_limited");
        var rows =
                db.queryForList(
                        "SELECT token_cipher FROM agent_google_connection WHERE tenant_id=? AND"
                                + " user_id=?",
                        s.tenant(),
                        s.user());
        if (rows.isEmpty()) throw new Failure(409, "gmail_not_connected");
        String refresh = crypt(rows.getFirst().get("token_cipher").toString(), owner(s), false);
        var access = token(Map.of("grant_type", "refresh_token", "refresh_token", refresh));
        String bearer = access.path("access_token").asText();
        if (bearer.isBlank()) throw new Failure(502, "gmail_authorization_failed");
        try {
            db.update(
                    "INSERT INTO"
                        + " agent_google_draft(tenant_id,user_id,operation_id,request_hash,status,created_at)"
                        + " VALUES(?,?,?,?,'STARTED',?)",
                    s.tenant(),
                    s.user(),
                    operation,
                    fingerprint,
                    System.currentTimeMillis());
        } catch (org.springframework.dao.DuplicateKeyException duplicate) {
            throw new Failure(409, "gmail_draft_in_progress");
        }
        try {
            String mime =
                    "Subject: "
                            + encodedSubject(subject)
                            + "\r\n"
                            + "MIME-Version: 1.0\r\n"
                            + "Content-Type: text/plain; charset=UTF-8\r\n"
                            + "Content-Transfer-Encoding: base64\r\n\r\n"
                            + Base64.getMimeEncoder(76, "\r\n".getBytes(StandardCharsets.US_ASCII))
                                    .encodeToString(body.getBytes(StandardCharsets.UTF_8));
            String raw =
                    Base64.getUrlEncoder()
                            .withoutPadding()
                            .encodeToString(mime.getBytes(StandardCharsets.UTF_8));
            var result =
                    send(
                            "https://gmail.googleapis.com/gmail/v1/users/me/drafts",
                            "application/json",
                            json.writeValueAsString(Map.of("message", Map.of("raw", raw))),
                            bearer);
            String id = result.path("id").asText();
            if (!id.matches("[A-Za-z0-9_-]{1,128}"))
                throw new Failure(502, "gmail_invalid_response");
            db.update(
                    "UPDATE agent_google_draft SET status='DONE',draft_id=? WHERE tenant_id=? AND"
                            + " user_id=? AND operation_id=?",
                    id,
                    s.tenant(),
                    s.user(),
                    operation);
            return Map.of("draftId", id);
        } catch (Exception ex) {
            LOG.warn(
                    "Gmail draft outcome unconfirmed; phase=draft_create failure={}",
                    ex instanceof Failure failure ? failure.code : ex.getClass().getSimpleName());
            throw new Failure(502, "gmail_draft_outcome_unknown");
        }
    }

    private JsonNode send(String url, String contentType, String body, String bearer) {
        try {
            var b =
                    HttpRequest.newBuilder(URI.create(url))
                            .timeout(java.time.Duration.ofSeconds(30))
                            .header("Content-Type", contentType)
                            .POST(HttpRequest.BodyPublishers.ofString(body));
            if (bearer != null) b.header("Authorization", "Bearer " + bearer);
            var r = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (var in = r.body()) {
                byte[] bytes = in.readNBytes(131073);
                if (r.statusCode() < 200 || r.statusCode() >= 300) {
                    LOG.warn(
                            "Google request rejected; phase={} upstream_status={}",
                            bearer == null ? "token" : "draft_create",
                            r.statusCode());
                    throw new Failure(502, "gmail_upstream_rejected");
                }
                if (bytes.length > 131072) throw new Failure(502, "gmail_invalid_response");
                return json.readTree(bytes);
            }
        } catch (Failure ex) {
            throw ex;
        } catch (Exception ex) {
            throw new Failure(502, "gmail_upstream_unavailable");
        }
    }

    private static String form(Map<String, String> values) {
        return values.entrySet().stream()
                .map(
                        e ->
                                URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)
                                        + "="
                                        + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(java.util.stream.Collectors.joining("&"));
    }
}
