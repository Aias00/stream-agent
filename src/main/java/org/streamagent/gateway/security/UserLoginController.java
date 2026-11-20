package org.streamagent.gateway.security;

import org.springframework.http.*;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.security.AccountInvitations;
import org.streamagent.domain.security.OidcLogin;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.domain.security.UserLogins;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.persistence.DurableStore;

import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Duration;
import java.util.*;

@RestController
@EnabledRole("gateway")
@RequestMapping("/api/login")
public class UserLoginController {
    @org.springframework.beans.factory.annotation.Autowired private LocalLoginOrigins localOrigins;

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.security.UnifiedBrowserSecurity unified;

    private static final String COOKIE = "stream_user_login";
    private final UserLogins logins;
    private final DatabaseTasks tasks;
    @org.springframework.beans.factory.annotation.Autowired private OidcLogin oidc;

    public UserLoginController(UserLogins logins, DatabaseTasks tasks) {
        this.logins = logins;
        this.tasks = tasks;
    }

    @org.springframework.beans.factory.annotation.Autowired private AccountInvitations invitations;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.infrastructure.observability.ExecutionTelemetry telemetry;

    public record InvitationToken(String token) {
        @Override
        public String toString() {
            return "InvitationToken[redacted]";
        }
    }

    public record InvitationPassword(String token, String password) {
        @Override
        public String toString() {
            return "InvitationPassword[redacted]";
        }
    }

    @PostMapping("/invitation")
    public Mono<AccountInvitations.Target> invitation(
            ServerHttpRequest request, @RequestBody InvitationToken body) {
        origin(request);
        return tasks.call(() -> invitations.inspect(body.token(), address(request)));
    }

    @PostMapping("/invitation/accept")
    public Mono<AccountInvitations.Target> invitation(
            ServerHttpRequest request, @RequestBody InvitationPassword body) {
        origin(request);
        return tasks.call(
                () -> invitations.accept(body.token(), body.password(), address(request)));
    }

    public record Credentials(String tenant, String loginName, String password, String accountKey) {
        @Override
        public String toString() {
            return "Credentials[redacted]";
        }
    }

    public record Change(String currentPassword, String newPassword, String accountKey) {
        @Override
        public String toString() {
            return "Change[redacted]";
        }
    }

    public record Refresh(String accountKey) {}

    @PostMapping("/sessions/revoke-others")
    public Mono<Map<String, Integer>> revokeOthers(
            ServerHttpRequest request, @RequestBody Refresh body) {
        origin(request);
        return tasks.call(
                () ->
                        Map.of(
                                "revoked",
                                logins.revokeOtherSessions(
                                        cookie(request), csrf(request), body.accountKey())));
    }

    @GetMapping("/sessions")
    public Mono<UserLogins.DeviceSessions> sessions(
            ServerHttpRequest request,
            @RequestParam String accountKey,
            @RequestParam(defaultValue = "") String cursor) {
        return tasks.call(() -> logins.sessions(cookie(request), accountKey, cursor));
    }

    @PostMapping("/sessions/{id}/revoke")
    public Mono<ResponseEntity<Void>> revokeSession(
            ServerHttpRequest request, @PathVariable String id, @RequestBody Refresh body) {
        origin(request);
        return tasks.call(
                () -> {
                    logins.revokeSession(cookie(request), csrf(request), body.accountKey(), id);
                    return ResponseEntity.noContent().build();
                });
    }

    @ModelAttribute
    void noStore(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("Pragma", "no-cache");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
        response.getHeaders().set("X-Frame-Options", "DENY");
        response.getHeaders().set("Referrer-Policy", "no-referrer");
    }

    public record SsoStart(String tenant, String accountKey) {}

    @PostMapping("/oidc/start")
    public Mono<ResponseEntity<Map<String, String>>> oidcStart(
            ServerHttpRequest request, @RequestBody SsoStart body) {
        origin(request);
        return tasks.call(
                () -> {
                    if (!logins.settings()
                            .publicOrigin()
                            .equals(single(request, HttpHeaders.ORIGIN)))
                        throw new UserLogins.Rejected(403, "oidc_requires_public_origin");
                    var started = oidc.start(body.tenant(), body.accountKey(), address(request));
                    return ResponseEntity.ok()
                            .header(
                                    HttpHeaders.SET_COOKIE,
                                    flowCookie(started.cookie(), OidcLogin.FLOW_TTL_MS).toString())
                            .body(Map.of("authorizationUrl", started.authorizationUrl()));
                });
    }

    @PostMapping(
            value = "/oidc/backchannel-logout",
            consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public Mono<ResponseEntity<Void>> backchannelLogout(
            org.springframework.web.server.ServerWebExchange exchange) {
        return exchange.getFormData()
                .onErrorMap(failure -> new UserLogins.Rejected(400, "invalid_logout_token"))
                .flatMap(
                        form ->
                                tasks.call(
                                        () -> {
                                            var tokens = form.get("logout_token");
                                            if (tokens == null || tokens.size() != 1)
                                                throw new UserLogins.Rejected(
                                                        400, "invalid_logout_token");
                                            boolean processed =
                                                    oidc.backchannelLogout(tokens.getFirst());
                                            logoutEvent(processed ? "accepted" : "duplicate");
                                            return ResponseEntity.ok().<Void>build();
                                        }))
                .onErrorResume(
                        failure -> {
                            logoutEvent(logoutOutcome(failure));
                            return Mono.just(
                                    ResponseEntity.status(
                                                    failure instanceof UserLogins.Rejected rejected
                                                                    && rejected.status == 404
                                                            ? 404
                                                            : 400)
                                            .<Void>build());
                        });
    }

    private void logoutEvent(String outcome) {
        if (telemetry != null) telemetry.event("agent.oidc.backchannel.logout", outcome);
    }

    private static String logoutOutcome(Throwable failure) {
        if (failure instanceof UserLogins.Rejected rejected) {
            if (rejected.status == 404) return "disabled";
            if (rejected.status < 500) return "invalid";
            if (Set.of("login_busy", "oidc_logout_busy").contains(rejected.code)) return "busy";
        }
        return failure instanceof DatabaseTasks.Rejected ? "busy" : "unavailable";
    }

    @GetMapping("/oidc/callback")
    public Mono<ResponseEntity<Void>> oidcCallback(ServerHttpRequest request) {
        return tasks.call(
                        () -> {
                            var issued =
                                    oidc.complete(
                                            query(request, "state"),
                                            flowCookie(request),
                                            query(request, "code"),
                                            query(request, "iss"),
                                            query(request, "error") != null);
                            return ResponseEntity.status(HttpStatus.SEE_OTHER)
                                    .location(URI.create("/"))
                                    .header(
                                            HttpHeaders.SET_COOKIE,
                                            cookie(
                                                            issued.cookie(),
                                                            logins.settings().sessionTtlMs())
                                                    .toString(),
                                            flowCookie("", 0).toString())
                                    .headers(
                                            headers -> {
                                                if (unifiedEnabled())
                                                    headers.add(
                                                            HttpHeaders.SET_COOKIE,
                                                            legacyCookie(request).toString());
                                            })
                                    .<Void>build();
                        })
                .onErrorResume(
                        ex ->
                                Mono.just(
                                        ResponseEntity.status(HttpStatus.SEE_OTHER)
                                                .location(
                                                        URI.create(
                                                                ex
                                                                                        instanceof
                                                                                        UserLogins
                                                                                                        .Rejected
                                                                                                rejected
                                                                                && rejected.status
                                                                                        < 500
                                                                        ? (rejected.code.equals(
                                                                                        "login_session_limit")
                                                                                ? "/?login_error=session_limit"
                                                                                : "/?login_error=oidc")
                                                                        : "/?login_error=unavailable"))
                                                .header(
                                                        HttpHeaders.SET_COOKIE,
                                                        flowCookie("", 0).toString())
                                                .build()));
    }

    private String query(ServerHttpRequest request, String name) {
        var values = request.getQueryParams().get(name);
        if (values == null) return null;
        if (values.size() != 1) throw new UserLogins.Rejected(401, "oidc_login_failed");
        return values.getFirst();
    }

    private ResponseCookie flowCookie(String value, long ttl) {
        return ResponseCookie.from("stream_oidc_flow", value)
                .path("/api/login/oidc")
                .httpOnly(true)
                .secure(logins.settings().cookieSecure())
                .sameSite("Lax")
                .maxAge(Duration.ofMillis(ttl))
                .build();
    }

    private String flowCookie(ServerHttpRequest request) {
        var values = request.getCookies().get("stream_oidc_flow");
        if (values == null || values.size() != 1) return null;
        return values.getFirst().getValue();
    }

    @PostMapping("/password")
    public Mono<ResponseEntity<Map<String, Object>>> password(
            ServerHttpRequest request, @RequestBody Credentials body) {
        origin(request);
        return tasks.call(
                () ->
                        issued(
                                logins.password(
                                        body.tenant(),
                                        body.loginName(),
                                        body.password(),
                                        address(request),
                                        body.accountKey()),
                                request));
    }

    @GetMapping("/session")
    public Mono<Map<String, Object>> session(ServerHttpRequest request) {
        if (!logins.enabled()) return Mono.just(Map.of("authenticated", false));
        return tasks.call(
                () -> {
                    try {
                        var session = logins.cookie(cookie(request));
                        var result =
                                new LinkedHashMap<String, Object>(
                                        Map.<String, Object>of(
                                                "authenticated",
                                                true,
                                                "tenant",
                                                session.tenant(),
                                                "user",
                                                session.user(),
                                                "displayName",
                                                session.displayName(),
                                                "csrfToken",
                                                session.csrf(),
                                                "expiresAt",
                                                session.expiresAt(),
                                                "passwordChangeRequired",
                                                session.passwordChangeRequired(),
                                                "hasPassword",
                                                session.hasPassword(),
                                                "accountKey",
                                                SessionSecurity.accountKey(
                                                        new SessionSecurity.Identity(
                                                                session.tenant(),
                                                                session.user(),
                                                                Set.of(),
                                                                Map.of(),
                                                                0))));
                        if (unified != null) result.putAll(unified.presentation(session));
                        return result;
                    } catch (UserLogins.Rejected ex) {
                        if (ex.status == 401) return Map.<String, Object>of("authenticated", false);
                        throw ex;
                    }
                });
    }

    @PostMapping("/token")
    public Mono<ResponseEntity<Map<String, Object>>> token(
            ServerHttpRequest request, @RequestBody Refresh body) {
        origin(request);
        return tasks.call(
                () ->
                        issued(
                                logins.token(cookie(request), csrf(request), body.accountKey()),
                                request));
    }

    @PostMapping("/password/change")
    public Mono<ResponseEntity<Map<String, Object>>> change(
            ServerHttpRequest request, @RequestBody Change body) {
        origin(request);
        return tasks.call(
                () ->
                        issued(
                                logins.changePassword(
                                        cookie(request),
                                        csrf(request),
                                        body.currentPassword(),
                                        body.newPassword(),
                                        address(request),
                                        body.accountKey()),
                                request));
    }

    @PostMapping("/logout")
    public Mono<ResponseEntity<Void>> logout(ServerHttpRequest request) {
        origin(request);
        return tasks.call(
                () -> {
                    boolean clear =
                            logins.logout(
                                    cookie(request),
                                    single(request, HttpHeaders.AUTHORIZATION),
                                    csrf(request));
                    var response = ResponseEntity.noContent();
                    if (clear)
                        response.header(HttpHeaders.SET_COOKIE, cookie(request, "", 0).toString());
                    return response.build();
                });
    }

    private ResponseEntity<Map<String, Object>> issued(
            UserLogins.Issued issued, ServerHttpRequest request) {
        var response = ResponseEntity.ok();
        if (issued.cookie() != null && !unifiedEnabled())
            response.header(
                    HttpHeaders.SET_COOKIE,
                    cookie(request, issued.cookie(), logins.settings().sessionTtlMs()).toString());
        var body = new LinkedHashMap<String, Object>(issued.body());
        if (unifiedEnabled() && body.containsKey("accessToken")) {
            var session = logins.browserToken((String) body.get("accessToken"));
            body.putAll(unified.presentation(session));
            body.put("tenant", session.tenant());
            body.put("user", session.user());
            body.put("displayName", session.displayName());
            body.put("authenticated", true);
        }
        if (unifiedEnabled()) {
            String raw = issued.cookie() != null ? issued.cookie() : cookie(request);
            if (raw != null)
                response.header(
                        HttpHeaders.SET_COOKIE,
                        cookie(request, raw, logins.settings().sessionTtlMs()).toString());
        }
        if (unifiedEnabled())
            response.header(HttpHeaders.SET_COOKIE, legacyCookie(request).toString());
        return response.body(body);
    }

    private boolean unifiedEnabled() {
        return unified != null && unified.enabled();
    }

    private ResponseCookie legacyCookie(ServerHttpRequest request) {
        return ResponseCookie.from(COOKIE, "")
                .path("/api/login")
                .httpOnly(true)
                .secure(logins.settings().cookieSecure() && !localOrigins.allows(request))
                .sameSite("Lax")
                .maxAge(Duration.ZERO)
                .build();
    }

    private ResponseCookie cookie(ServerHttpRequest request, String value, long ttl) {
        return ResponseCookie.from(COOKIE, value)
                .path(unifiedEnabled() ? "/api" : "/api/login")
                .httpOnly(true)
                .secure(logins.settings().cookieSecure() && !localOrigins.allows(request))
                .sameSite("Lax")
                .maxAge(Duration.ofMillis(ttl))
                .build();
    }

    private ResponseCookie cookie(String value, long ttl) {
        return ResponseCookie.from(COOKIE, value)
                .path(unifiedEnabled() ? "/api" : "/api/login")
                .httpOnly(true)
                .secure(logins.settings().cookieSecure())
                .sameSite("Lax")
                .maxAge(Duration.ofMillis(ttl))
                .build();
    }

    private String cookie(ServerHttpRequest request) {
        var values = request.getCookies().get(COOKIE);
        if (values == null) return null;
        if (values.size() != 1) throw new UserLogins.Rejected(401, "login_session_required");
        return values.getFirst().getValue();
    }

    private String csrf(ServerHttpRequest request) {
        return single(request, "X-CSRF-Token");
    }

    private String single(ServerHttpRequest request, String name) {
        var values = request.getHeaders().get(name);
        if (values == null) return null;
        if (values.size() != 1) throw new UserLogins.Rejected(403, "invalid_login_proof");
        return values.getFirst();
    }

    private void origin(ServerHttpRequest request) {
        if (!logins.enabled()) throw new UserLogins.Rejected(404, "user_login_disabled");
        String origin = single(request, HttpHeaders.ORIGIN),
                expected = logins.settings().publicOrigin();
        if (expected.isEmpty()) {
            var uri = request.getURI();
            int port = uri.getPort();
            expected =
                    uri.getScheme()
                            + "://"
                            + uri.getHost()
                            + (port < 0
                                            || port == 80 && uri.getScheme().equals("http")
                                            || port == 443 && uri.getScheme().equals("https")
                                    ? ""
                                    : ":" + port);
        }
        boolean local = localOrigins.allows(request);
        if (!org.streamagent.infrastructure.transport.PageLoginOrigins.matches(request)
                && !local
                && (origin == null || !origin.equals(expected)))
            throw new UserLogins.Rejected(403, "invalid_login_origin");
        String site = request.getHeaders().getFirst("Sec-Fetch-Site");
        if (site != null && !Set.of("same-origin", "none").contains(site))
            throw new UserLogins.Rejected(403, "invalid_login_origin");
        if (!local
                && logins.settings().cookieSecure()
                && !"https".equals(request.getURI().getScheme())
                && !expected.startsWith("https://"))
            throw new UserLogins.Rejected(403, "secure_login_transport_required");
    }

    private static String address(ServerHttpRequest request) {
        var value = request.getRemoteAddress();
        return value == null
                ? "unknown"
                : value.getAddress() == null
                        ? value.getHostString()
                        : value.getAddress().getHostAddress();
    }

    @ExceptionHandler(UserLogins.Rejected.class)
    public ResponseEntity<Map<String, String>> rejected(UserLogins.Rejected ex) {
        return ResponseEntity.status(ex.status).body(Map.of("error", ex.code));
    }

    @ExceptionHandler(DurableStore.ProtocolException.class)
    public ResponseEntity<Map<String, String>> denied() {
        return ResponseEntity.status(401).body(Map.of("error", "invalid_login"));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalid() {
        return ResponseEntity.badRequest().body(Map.of("error", "invalid_login_request"));
    }
}
