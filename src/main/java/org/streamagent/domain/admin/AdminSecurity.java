package org.streamagent.domain.admin;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Duration;
import java.util.*;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Separate cookie authentication for the browser console; JWT scopes never confer administration.
 */
@Component
public class AdminSecurity {
    public static final String COOKIE = "stream_agent_admin";
    public static final String CSRF_HEADER = "X-CSRF-Token";
    private static final long TTL = Duration.ofMinutes(30).toMillis();
    private static final SecureRandom RANDOM = new SecureRandom();

    public static final class Rejected extends RuntimeException {
        public final HttpStatus status;
        public final String code;

        public Rejected(HttpStatus status, String code) {
            super(code);
            this.status = status;
            this.code = code;
        }
    }

    public record Session(String actor, String csrfToken, long expiresAt) {}

    public record Login(Session session, ResponseCookie cookie) {}

    private static final class Attempts {
        long at;
        int count;

        Attempts(long now) {
            at = now;
        }
    }

    private final Map<String, Attempts> attempts = new HashMap<>();
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final AdminAudit audit;
    private final boolean enabled, secure;
    private final String key, publicOrigin;
    private String fingerprint, consolePassword = "";
    private org.streamagent.infrastructure.transport.LoopbackOrigins localOrigins =
            new org.streamagent.infrastructure.transport.LoopbackOrigins("");

    public void configureLocalOrigins(String configured) {
        configureLocalOrigins(configured, "");
    }

    @org.springframework.beans.factory.annotation.Autowired
    public void configureLocalOrigins(
            @Value("${agent.admin.local-origins:}") String configured,
            @Value("${agent.admin.tailscale-origins:}") String tailscale) {
        localOrigins =
                new org.streamagent.infrastructure.transport.LoopbackOrigins(configured, tailscale);
    }

    private long globalAt;
    private int globalCount;

    public AdminSecurity(
            JdbcTemplate db,
            TransactionTemplate tx,
            AdminAudit audit,
            @Value("${agent.admin.console-enabled:false}") boolean enabled,
            @Value("${agent.admin.key:}") String key,
            @Value("${agent.admin.cookie-secure:true}") boolean secure,
            @Value("${agent.admin.public-origin:}") String publicOrigin) {
        this.db = db;
        this.tx = tx;
        this.audit = audit;
        this.enabled = enabled;
        this.secure = secure;
        this.key = key;
        if (enabled
                && (key == null
                        || key.getBytes(StandardCharsets.UTF_8).length < 32
                        || key.length() > 4096))
            throw new IllegalArgumentException(
                    "admin console requires an admin key of at least 32 UTF-8 bytes");
        if (publicOrigin != null && !publicOrigin.isBlank()) {
            var configured = URI.create(publicOrigin);
            if (configured.getQuery() != null
                    || configured.getFragment() != null
                    || configured.getPath() != null
                            && !Set.of("", "/").contains(configured.getPath()))
                throw new IllegalArgumentException(
                        "admin public origin must not contain a path, query or fragment");
        }
        this.publicOrigin =
                publicOrigin == null || publicOrigin.isBlank() ? "" : origin(publicOrigin);
        fingerprint = hash("admin-key:" + (key == null ? "" : key));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public void configurePassword(@Value("${agent.admin.console-password:}") String password) {
        if (password == null || password.isEmpty()) return;
        if (password.length() < 12 || password.length() > 128)
            throw new IllegalArgumentException(
                    "admin console password must contain 12–128 characters");
        consolePassword = password;
        fingerprint = hash("admin-console-password:" + hash(password) + ":" + key);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.security.UnifiedBrowserSecurity unified;

    @Value("${agent.admin.legacy-login-enabled:false}")
    private boolean legacyLoginEnabled;

    @Value("${agent.admin.legacy-authority-source:}")
    private String legacyAuthoritySource = "";

    private void legacyMode() {
        if (!legacyLoginEnabled || legacyAuthoritySource.isBlank())
            throw new Rejected(HttpStatus.GONE, "legacy_admin_login_disabled");
    }

    public void available() {
        if (!enabled) throw new Rejected(HttpStatus.NOT_FOUND, "admin_console_disabled");
    }

    public Login login(ServerHttpRequest request, String supplied) {
        available();
        if (unified != null && unified.enabled())
            throw new Rejected(HttpStatus.GONE, "use_account_login");
        legacyMode();
        requireOrigin(request);
        requireSecureTransport(request);
        consumeAttempt(request);
        if (supplied == null
                || supplied.length() > 4096
                || !MessageDigest.isEqual(
                        (consolePassword.isEmpty() ? key : consolePassword)
                                .getBytes(StandardCharsets.UTF_8),
                        supplied.getBytes(StandardCharsets.UTF_8)))
            throw new Rejected(
                    HttpStatus.UNAUTHORIZED,
                    consolePassword.isEmpty() ? "invalid_admin_key" : "invalid_admin_password");
        String raw = random(), csrf = csrf(raw), actor = "admin:" + fingerprint.substring(0, 16);
        long now = System.currentTimeMillis(), expires = now + TTL;
        return tx.execute(
                status -> {
                    db.update(
                            "DELETE FROM agent_admin_session WHERE expires_at<=? OR"
                                    + " key_fingerprint<>?",
                            now,
                            fingerprint);
                    db.update(
                            "INSERT INTO"
                                + " agent_admin_session(session_hash,csrf_hash,actor_id,key_fingerprint,expires_at,created_at)"
                                + " VALUES(?,?,?,?,?,?)",
                            hash(raw),
                            hash(csrf),
                            actor,
                            fingerprint,
                            expires,
                            now);
                    audit.record(
                            actor,
                            "",
                            "",
                            "admin_login",
                            Map.of("legacy_authority_source", legacyAuthoritySource));
                    return new Login(new Session(actor, csrf, expires), cookie(request, raw, TTL));
                });
    }

    public Session authenticate(ServerHttpRequest request, boolean mutation) {
        available();
        if (unified != null && unified.enabled()) return unified.administrator(request, mutation);
        legacyMode();
        if (mutation) {
            requireOrigin(request);
            requireSecureTransport(request);
        }
        String raw = token(request);
        var rows =
                db.queryForList(
                        "SELECT csrf_hash,actor_id,key_fingerprint,expires_at FROM"
                                + " agent_admin_session WHERE session_hash=?",
                        hash(raw));
        if (rows.isEmpty()) throw new Rejected(HttpStatus.UNAUTHORIZED, "admin_session_required");
        var row = rows.getFirst();
        long expires = ((Number) row.get("expires_at")).longValue();
        if (expires <= System.currentTimeMillis()
                || !fingerprint.equals(row.get("key_fingerprint")))
            throw new Rejected(HttpStatus.UNAUTHORIZED, "admin_session_expired");
        String csrf = csrf(raw);
        if (!hash(csrf).equals(row.get("csrf_hash")))
            throw new Rejected(HttpStatus.UNAUTHORIZED, "admin_session_expired");
        if (mutation) {
            var values = request.getHeaders().get(CSRF_HEADER);
            if (values == null
                    || values.size() != 1
                    || !MessageDigest.isEqual(
                            csrf.getBytes(StandardCharsets.UTF_8),
                            values.getFirst().getBytes(StandardCharsets.UTF_8)))
                throw new Rejected(HttpStatus.FORBIDDEN, "invalid_admin_csrf");
        }
        return new Session((String) row.get("actor_id"), csrf, expires);
    }

    public ResponseCookie logout(ServerHttpRequest request) {
        if (unified != null && unified.enabled())
            throw new Rejected(HttpStatus.GONE, "use_account_logout");
        var session = authenticate(request, true);
        String raw = token(request);
        tx.executeWithoutResult(
                status -> {
                    db.update("DELETE FROM agent_admin_session WHERE session_hash=?", hash(raw));
                    audit.record(session.actor(), "", "", "admin_logout", Map.of());
                });
        return cookie(request, "", 0);
    }

    private String token(ServerHttpRequest request) {
        var cookies = request.getCookies().get(COOKIE);
        if (cookies == null
                || cookies.size() != 1
                || !cookies.getFirst().getValue().matches("[A-Za-z0-9_-]{43}"))
            throw new Rejected(HttpStatus.UNAUTHORIZED, "admin_session_required");
        return cookies.getFirst().getValue();
    }

    private void requireOrigin(ServerHttpRequest request) {
        var values = request.getHeaders().get(HttpHeaders.ORIGIN);
        if (values == null || values.size() != 1)
            throw new Rejected(HttpStatus.FORBIDDEN, "invalid_admin_origin");
        String supplied = values.getFirst();
        String expected =
                publicOrigin.isEmpty() ? origin(request.getURI().toString()) : publicOrigin;
        if (!supplied.equals(expected)
                && !org.streamagent.infrastructure.transport.PageLoginOrigins.matches(request))
            throw new Rejected(HttpStatus.FORBIDDEN, "invalid_admin_origin");
        String fetchSite = request.getHeaders().getFirst("Sec-Fetch-Site");
        if (fetchSite != null && !Set.of("same-origin", "none").contains(fetchSite))
            throw new Rejected(HttpStatus.FORBIDDEN, "invalid_admin_origin");
    }

    private void requireSecureTransport(ServerHttpRequest request) {
        if (org.streamagent.infrastructure.transport.PageLoginOrigins.matches(request)) return;
        if (secure
                && !"https".equalsIgnoreCase(request.getURI().getScheme())
                && !(publicOrigin.startsWith("https://")
                        && publicOrigin.equals(request.getHeaders().getOrigin())))
            throw new Rejected(HttpStatus.FORBIDDEN, "secure_admin_transport_required");
    }

    private static String origin(String value) {
        try {
            var uri = URI.create(value);
            String scheme = uri.getScheme(), host = uri.getHost();
            if (!Set.of("http", "https").contains(scheme)
                    || host == null
                    || uri.getUserInfo() != null)
                throw new IllegalArgumentException("invalid admin public origin");
            int port = uri.getPort();
            String authority = host.toLowerCase(Locale.ROOT);
            if (port != -1
                    && !(scheme.equals("http") && port == 80)
                    && !(scheme.equals("https") && port == 443)) authority += ":" + port;
            return scheme + "://" + authority;
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("invalid admin public origin", ex);
        }
    }

    private synchronized void consumeAttempt(ServerHttpRequest request) {
        long now = System.currentTimeMillis();
        attempts.entrySet().removeIf(entry -> now - entry.getValue().at >= 60000);
        if (now - globalAt >= 60000) {
            globalAt = now;
            globalCount = 0;
        }
        var address = request.getRemoteAddress();
        String remote =
                address == null
                        ? "unknown"
                        : address.getAddress() == null
                                ? address.getHostString()
                                : address.getAddress().getHostAddress();
        var state = attempts.get(remote);
        if (globalCount >= 60
                || state != null && state.count >= 10
                || state == null && attempts.size() >= 1024)
            throw new Rejected(HttpStatus.TOO_MANY_REQUESTS, "admin_login_rate_limited");
        if (state == null) {
            state = new Attempts(now);
            attempts.put(remote, state);
        }
        state.count++;
        globalCount++;
    }

    private ResponseCookie cookie(ServerHttpRequest request, String value, long ttl) {
        return ResponseCookie.from(COOKIE, value)
                .path("/api/admin/console")
                .httpOnly(true)
                .secure(
                        secure
                                && !org.streamagent.infrastructure.transport.PageLoginOrigins.http(
                                        request))
                .sameSite("Strict")
                .maxAge(Duration.ofMillis(ttl))
                .build();
    }

    private String csrf(String raw) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getUrlEncoder()
                    .withoutPadding()
                    .encodeToString(mac.doFinal(("csrf:" + raw).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("admin CSRF unavailable", ex);
        }
    }

    private static String random() {
        byte[] value = new byte[32];
        RANDOM.nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private static String hash(String value) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
