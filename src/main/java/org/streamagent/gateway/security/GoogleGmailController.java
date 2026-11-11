package org.streamagent.gateway.security;

import org.springframework.http.*;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.domain.integration.GoogleGmail;
import org.streamagent.domain.security.UserLogins;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

@RestController
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
@RequestMapping("/api/login/google")
public final class GoogleGmailController {
    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.integration.GmailDelivery delivery;

    private final UserLogins logins;
    private final GoogleGmail gmail;
    private final DatabaseTasks tasks;

    public GoogleGmailController(UserLogins logins, GoogleGmail gmail, DatabaseTasks tasks) {
        this.logins = logins;
        this.gmail = gmail;
        this.tasks = tasks;
    }

    @ModelAttribute
    void headers(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("Referrer-Policy", "no-referrer");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    private UserLogins.LoginSession session(ServerHttpRequest request, boolean mutation) {
        var cookies = request.getCookies().get("stream_user_login");
        if (cookies == null || cookies.size() != 1)
            throw new UserLogins.Rejected(401, "login_session_required");
        var s = logins.cookie(cookies.getFirst().getValue());
        if (s.passwordChangeRequired())
            throw new UserLogins.Rejected(403, "password_change_required");
        String expectedAccount = request.getHeaders().getFirst("X-Mail-Account");
        if (expectedAccount != null
                && !expectedAccount.equals(
                        org.streamagent.domain.security.SessionSecurity.accountKey(
                                new org.streamagent.domain.security.SessionSecurity.Identity(
                                        s.tenant(), s.user(), Set.of(), Map.of(), 0))))
            throw new UserLogins.Rejected(409, "login_account_changed");
        if (mutation) {
            String proof = request.getHeaders().getFirst("X-CSRF-Token");
            String origin = request.getHeaders().getFirst("Origin"),
                    site = request.getHeaders().getFirst("Sec-Fetch-Site");
            boolean allowed =
                    org.streamagent.infrastructure.transport.PageLoginOrigins.matches(request)
                            || origin != null
                                    && !logins.settings().publicOrigin().isEmpty()
                                    && origin.equals(logins.settings().publicOrigin());
            if (!allowed
                    || site != null && !Set.of("same-origin", "none").contains(site)
                    || proof == null
                    || !MessageDigest.isEqual(
                            proof.getBytes(StandardCharsets.UTF_8),
                            s.csrf().getBytes(StandardCharsets.UTF_8)))
                throw new UserLogins.Rejected(403, "invalid_login_csrf");
        }
        return s;
    }

    @GetMapping("/status")
    public Mono<Map<String, Object>> status(ServerHttpRequest request) {
        return tasks.call(() -> gmail.status(session(request, false)));
    }

    @PostMapping("/check")
    public Mono<Map<String, Object>> check(ServerHttpRequest request) {
        return tasks.call(() -> gmail.check(session(request, true)));
    }

    @PostMapping("/start")
    public Mono<Map<String, String>> start(
            ServerHttpRequest request,
            @RequestBody(required = false) Map<String, Boolean> options) {
        return tasks.call(
                () -> {
                    var s = session(request, true);
                    String origin = request.getHeaders().getFirst("Origin");
                    return Map.of(
                            "authorizationUrl",
                            gmail.start(
                                    s,
                                    origin + "/api/login/google/callback",
                                    options != null
                                            && Boolean.TRUE.equals(options.get("aliases"))));
                });
    }

    @GetMapping("/callback")
    public Mono<ResponseEntity<Void>> callback(ServerHttpRequest request) {
        return tasks.call(
                () -> {
                    try {
                        var s = session(request, false);
                        gmail.complete(s, single(request, "state"), single(request, "code"));
                        return redirect("connected");
                    } catch (GoogleGmail.Failure | UserLogins.Rejected failure) {
                        return redirect("authorization_failed");
                    }
                });
    }

    private static String single(ServerHttpRequest request, String name) {
        var values = request.getQueryParams().get(name);
        if (values == null || values.size() != 1) return null;
        return values.getFirst();
    }

    private static ResponseEntity<Void> redirect(String result) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
                .location(URI.create("/settings/mail?gmail=" + result))
                .build();
    }

    public record Draft(String operationId, String subject, String body) {
        @Override
        public String toString() {
            return "Draft[redacted]";
        }
    }

    @PostMapping("/drafts")
    public Mono<Map<String, String>> draft(ServerHttpRequest request, @RequestBody Draft body) {
        return tasks.call(
                () ->
                        gmail.draft(
                                session(request, true),
                                body.operationId(),
                                body.subject(),
                                body.body()));
    }

    public record Prepare(
            String operationId,
            List<String> to,
            List<String> cc,
            String subject,
            String body,
            String from) {
        @Override
        public String toString() {
            return "MailPreparation[redacted]";
        }
    }

    public record Confirmation(String operationId, String confirmationToken) {
        @Override
        public String toString() {
            return "MailConfirmation[redacted]";
        }
    }

    @PostMapping("/send/prepare")
    public Mono<org.streamagent.domain.integration.GmailDelivery.Preview> prepare(
            ServerHttpRequest request, @RequestBody Prepare body) {
        return tasks.call(
                () ->
                        delivery.prepare(
                                session(request, true),
                                body.operationId(),
                                body.to(),
                                body.cc(),
                                body.subject(),
                                body.body(),
                                body.from()));
    }

    @GetMapping("/senders")
    public Mono<org.streamagent.domain.integration.GmailDelivery.Senders> senders(
            ServerHttpRequest request) {
        return tasks.call(() -> delivery.senders(session(request, false)));
    }

    public record Preference(String defaultSender, long expectedRevision) {}

    @GetMapping("/preferences")
    public Mono<Map<String, Object>> preferences(ServerHttpRequest request) {
        return tasks.call(() -> delivery.preferences(session(request, false)));
    }

    @PostMapping("/preferences")
    public Mono<Map<String, Object>> preferences(
            ServerHttpRequest request, @RequestBody Preference body) {
        return tasks.call(
                () ->
                        delivery.savePreferences(
                                session(request, true),
                                body.defaultSender(),
                                body.expectedRevision()));
    }

    @GetMapping("/deliveries")
    public Mono<Map<String, Object>> deliveries(
            ServerHttpRequest request, @RequestParam(defaultValue = "30") int limit) {
        return tasks.call(() -> delivery.history(session(request, false), limit));
    }

    @PostMapping("/send/confirm")
    public Mono<Map<String, String>> confirm(
            ServerHttpRequest request, @RequestBody Confirmation body) {
        return tasks.call(
                () ->
                        delivery.sendConfirmed(
                                session(request, true),
                                body.operationId(),
                                body.confirmationToken()));
    }

    @PostMapping("/disconnect")
    public Mono<Map<String, Boolean>> disconnect(ServerHttpRequest request) {
        return tasks.call(
                () -> {
                    gmail.disconnect(session(request, true));
                    return Map.of("disconnected", true);
                });
    }

    @ExceptionHandler(GoogleGmail.Failure.class)
    public ResponseEntity<Map<String, String>> failure(GoogleGmail.Failure ex) {
        return ResponseEntity.status(ex.status).body(Map.of("error", ex.code));
    }

    @ExceptionHandler(UserLogins.Rejected.class)
    public ResponseEntity<Map<String, String>> rejected(UserLogins.Rejected ex) {
        return ResponseEntity.status(ex.status).body(Map.of("error", ex.code));
    }
}
