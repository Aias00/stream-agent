package org.streamagent.domain.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.infrastructure.transport.LoginOriginPolicy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Only the existing revocable account session authenticates a human browser. */
@Component
public final class UnifiedBrowserSecurity {
    private final UserLogins logins;
    private final PlatformAuthorities authority;
    private final LoginOriginPolicy local;
    private final boolean enabled;

    @Value("${agent.login.trusted-http-origins:}")
    private String trustedHttpOrigins = "";

    public UnifiedBrowserSecurity(
            UserLogins logins,
            PlatformAuthorities authority,
            LoginOriginPolicy local,
            @Value("${agent.login.unified-enabled:false}") boolean enabled) {
        this.logins = logins;
        this.authority = authority;
        this.local = local;
        this.enabled = enabled;
        if (enabled && !logins.enabled())
            throw new IllegalArgumentException("unified login requires account login");
    }

    public boolean enabled() {
        return enabled;
    }

    public UserLogins.LoginSession authenticate(ServerHttpRequest request, boolean mutation) {
        try {
            if (!enabled) throw new UserLogins.Rejected(404, "unified_login_disabled");
            secure(request);
            var cookies = request.getCookies().get("stream_user_login");
            if (cookies != null && cookies.size() != 1)
                throw new UserLogins.Rejected(401, "login_session_required");
            String bearer = single(request, HttpHeaders.AUTHORIZATION);
            UserLogins.LoginSession session;
            if (bearer != null) {
                if (!bearer.startsWith("Bearer sa_"))
                    throw new UserLogins.Rejected(401, "account_session_required");
                session = logins.browserToken(bearer.substring(7));
                if (cookies != null
                        && !logins.cookie(cookies.getFirst().getValue()).id().equals(session.id()))
                    throw new UserLogins.Rejected(401, "login_account_changed");
            } else session = logins.cookie(cookies == null ? null : cookies.getFirst().getValue());
            logins.requireBrowserAccess(session);
            if (session.passwordChangeRequired())
                throw new UserLogins.Rejected(403, "password_change_required");
            if (mutation) {
                origin(request);
                String csrf = single(request, "X-CSRF-Token");
                if (csrf == null
                        || !MessageDigest.isEqual(
                                csrf.getBytes(StandardCharsets.UTF_8),
                                session.csrf().getBytes(StandardCharsets.UTF_8)))
                    throw new UserLogins.Rejected(403, "invalid_login_csrf");
            }
            return session;
        } catch (UserLogins.Rejected ex) {
            throw new AdminSecurity.Rejected(
                    org.springframework.http.HttpStatus.valueOf(ex.status), ex.code);
        } catch (org.streamagent.infrastructure.persistence.DurableStore.ProtocolException ex) {
            throw new AdminSecurity.Rejected(
                    org.springframework.http.HttpStatus.UNAUTHORIZED, "account_session_required");
        }
    }

    public AdminSecurity.Session administrator(ServerHttpRequest request, boolean mutation) {
        var session = authenticate(request, mutation);
        if (!authority.administrator(session.tenant(), session.user()))
            throw new AdminSecurity.Rejected(
                    org.springframework.http.HttpStatus.FORBIDDEN,
                    "platform_administrator_required");
        return new AdminSecurity.Session(
                PlatformAuthorities.actor(session.tenant(), session.user()),
                session.csrf(),
                session.expiresAt());
    }

    public Map<String, Object> presentation(UserLogins.LoginSession session) {
        logins.requireBrowserAccess(session);
        boolean admin =
                !session.passwordChangeRequired()
                        && authority.administrator(session.tenant(), session.user());
        return Map.of(
                "unifiedLogin",
                enabled,
                "uiRole",
                admin ? "administrator" : "ordinary-user",
                "capabilities",
                Map.of(
                        "platformManagement",
                        admin,
                        "businessWorkspace",
                        !session.passwordChangeRequired()));
    }

    private String single(ServerHttpRequest r, String name) {
        var values = r.getHeaders().get(name);
        if (values == null) return null;
        if (values.size() != 1) throw new UserLogins.Rejected(403, "invalid_login_proof");
        return values.getFirst();
    }

    private String expected(ServerHttpRequest r) {
        String origin = logins.settings().publicOrigin();
        if (!origin.isEmpty()) return origin;
        var u = r.getURI();
        int p = u.getPort();
        return u.getScheme()
                + "://"
                + u.getHost()
                + (p < 0
                                || p == 80 && u.getScheme().equals("http")
                                || p == 443 && u.getScheme().equals("https")
                        ? ""
                        : ":" + p);
    }

    private boolean localTransport(ServerHttpRequest r) {
        var remote = r.getRemoteAddress();
        return remote != null
                && remote.getAddress() != null
                && remote.getAddress().isLoopbackAddress()
                && (Set.of("127.0.0.1", "localhost", "[::1]", "::1").contains(r.getURI().getHost())
                        || "http".equals(r.getURI().getScheme())
                                && Arrays.stream(trustedHttpOrigins.split(","))
                                        .map(String::strip)
                                        .filter(value -> !value.isEmpty())
                                        .anyMatch(
                                                value ->
                                                        value.equals(
                                                                "http://"
                                                                        + r.getURI()
                                                                                .getRawAuthority())));
    }

    private void secure(ServerHttpRequest r) {
        if (!logins.settings().cookieSecure()
                || "https".equalsIgnoreCase(r.getURI().getScheme())
                || localTransport(r)) return;
        // A configured HTTPS origin may terminate on the same host's private loopback proxy.
        var remote = r.getRemoteAddress();
        String configured = logins.settings().publicOrigin();
        if (configured.startsWith("https://")
                && remote != null
                && remote.getAddress() != null
                && remote.getAddress().isLoopbackAddress()
                && java.net.URI.create(configured).getHost().equalsIgnoreCase(r.getURI().getHost()))
            return;
        throw new UserLogins.Rejected(403, "secure_login_transport_required");
    }

    private void origin(ServerHttpRequest r) {
        String origin = single(r, HttpHeaders.ORIGIN);
        if (origin == null
                || !origin.equals(expected(r))
                        && !org.streamagent.infrastructure.transport.PageLoginOrigins.matches(r))
            throw new UserLogins.Rejected(403, "invalid_login_origin");
        String site = single(r, "Sec-Fetch-Site");
        if (site != null && !Set.of("same-origin", "none").contains(site))
            throw new UserLogins.Rejected(403, "invalid_login_origin");
    }
}
