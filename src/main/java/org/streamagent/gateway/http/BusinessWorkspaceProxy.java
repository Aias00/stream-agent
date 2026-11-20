package org.streamagent.gateway.http;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.*;

import reactor.core.publisher.Mono;

import java.net.*;
import java.nio.file.*;
import java.util.*;

/** Deployment-registered business UIs retain their own sessions, CSRF and operation authority. */
@RestController
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
public final class BusinessWorkspaceProxy {
    public record Target(String id, String url, String origin, String bridgeKey) {}

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.admin.AdminSecurity admin;

    private final Map<String, Target> targets;
    private final WebClient client =
            WebClient.builder()
                    .clientConnector(
                            new ReactorClientHttpConnector(
                                    reactor.netty.http.client.HttpClient.create()
                                            .option(
                                                    io.netty.channel.ChannelOption
                                                            .CONNECT_TIMEOUT_MILLIS,
                                                    3000)
                                            .responseTimeout(java.time.Duration.ofSeconds(120))))
                    .build();
    private final String publicOrigin;

    @Value("${agent.review.replacement.enabled:false}")
    private boolean javaReplacement;

    public BusinessWorkspaceProxy(
            @Value("${agent.workbench.business-apps-file:}") String file,
            @Value("${agent.login.public-origin:}") String publicOrigin,
            ObjectMapper json)
            throws Exception {
        this.publicOrigin = publicOrigin;
        var map = new HashMap<String, Target>();
        if (!file.isBlank()) {
            var path = Path.of(file);
            if (Files.size(path) > 65536)
                throw new IllegalArgumentException("business app manifest too large");
            for (var t : json.readValue(Files.readString(path), Target[].class)) {
                var uri = URI.create(t.url());
                var origin = URI.create(t.origin());
                if (!t.id().matches("[a-z0-9-]{1,40}")
                        || !"http".equals(uri.getScheme())
                        || !Set.of("127.0.0.1", "localhost").contains(uri.getHost())
                        || uri.getUserInfo() != null
                        || uri.getQuery() != null
                        || uri.getFragment() != null
                        || uri.getPath().endsWith("/")
                        || !Set.of("http", "https").contains(origin.getScheme())
                        || origin.getHost() == null
                        || origin.getUserInfo() != null
                        || origin.getQuery() != null
                        || origin.getFragment() != null
                        || !origin.getPath().isEmpty())
                    throw new IllegalArgumentException("invalid business app target");
                if (map.put(t.id(), t) != null)
                    throw new IllegalArgumentException("duplicate business app target");
            }
        }
        targets = Map.copyOf(map);
    }

    @RequestMapping("/business-apps/{app}/**")
    public Mono<Void> proxy(@PathVariable String app, ServerWebExchange exchange) {
        // Replaced deployment route is terminal: never fall through to the old Python target.
        if (javaReplacement && "repo-triage".equals(app)) {
            if (exchange.getRequest().getMethod() == HttpMethod.GET
                    && Set.of("/business-apps/repo-triage/", "/business-apps/repo-triage")
                            .contains(exchange.getRequest().getURI().getPath())) {
                exchange.getResponse().setStatusCode(HttpStatus.SEE_OTHER);
                exchange.getResponse().getHeaders().setLocation(URI.create("/business/reviews"));
                return exchange.getResponse().setComplete();
            }
            throw new ResponseStatusException(HttpStatus.GONE, "python_review_entry_retired");
        }
        var target = targets.get(app);
        if (target == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var incoming = exchange.getRequest();
        if (target.bridgeKey() != null) {
            if (!target.bridgeKey().matches("[A-Za-z0-9_-]{43,100}"))
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        String prefix = "/business-apps/" + app;
        String suffix = incoming.getURI().getRawPath().substring(prefix.length());
        if (!suffix.startsWith("/")
                || suffix.contains("..")
                || suffix.toLowerCase(Locale.ROOT).matches(".*%(2e|2f|5c).*"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        if (incoming.getMethod() != HttpMethod.GET && incoming.getMethod() != HttpMethod.POST)
            throw new ResponseStatusException(HttpStatus.METHOD_NOT_ALLOWED);
        if (incoming.getMethod() == HttpMethod.POST) {
            long length = incoming.getHeaders().getContentLength();
            if (length < 1 || length > 8192)
                throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
            String origin = incoming.getHeaders().getOrigin();
            if (incoming.getHeaders().getOrEmpty("Origin").size() != 1)
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            if (!org.streamagent.infrastructure.transport.PageLoginOrigins.matches(incoming)
                    && !(origin != null && !publicOrigin.isBlank() && origin.equals(publicOrigin)))
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            String site = incoming.getHeaders().getFirst("Sec-Fetch-Site");
            if (site != null && !Set.of("same-origin", "none").contains(site))
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        String query = incoming.getURI().getRawQuery();
        String url = target.url() + suffix + (query == null ? "" : "?" + query);
        return Mono.fromCallable(
                        () -> {
                            if (target.bridgeKey() != null) {
                                try {
                                    admin.authenticate(incoming, false);
                                } catch (
                                        org.streamagent.domain.admin.AdminSecurity.Rejected error) {
                                    throw new ResponseStatusException(error.status, error.code);
                                }
                            }
                            return true;
                        })
                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                .flatMap(
                        authorized ->
                                client.method(incoming.getMethod())
                                        .uri(URI.create(url))
                                        .headers(
                                                h -> {
                                                    if (target.bridgeKey() != null)
                                                        h.set(
                                                                "X-Workspace-Bridge",
                                                                target.bridgeKey());
                                                    for (String name :
                                                            List.of(
                                                                    "Cookie",
                                                                    "Content-Type",
                                                                    "X-CSRF-Token",
                                                                    "Accept",
                                                                    "Last-Event-ID")) {
                                                        String v =
                                                                incoming.getHeaders()
                                                                        .getFirst(name);
                                                        if (v != null) h.set(name, v);
                                                    }
                                                    if (incoming.getMethod() == HttpMethod.POST) {
                                                        h.setOrigin(target.origin());
                                                        h.setContentLength(
                                                                incoming.getHeaders()
                                                                        .getContentLength());
                                                    }
                                                })
                                        .body(
                                                incoming.getBody(),
                                                org.springframework.core.io.buffer.DataBuffer.class)
                                        .exchangeToMono(
                                                response -> {
                                                    var out = exchange.getResponse();
                                                    out.setStatusCode(response.statusCode());
                                                    out.getHeaders().setCacheControl("no-store");
                                                    for (String name :
                                                            List.of(
                                                                    "Content-Type",
                                                                    "X-Content-Type-Options")) {
                                                        String v =
                                                                response.headers()
                                                                        .asHttpHeaders()
                                                                        .getFirst(name);
                                                        if (v != null)
                                                            out.getHeaders().set(name, v);
                                                    }
                                                    for (String value :
                                                            response.headers()
                                                                    .asHttpHeaders()
                                                                    .getOrEmpty("Set-Cookie")) {
                                                        String cookie =
                                                                value.replaceAll(
                                                                        "(?i);\\s*Path=[^;]*",
                                                                        "; Path=" + prefix);
                                                        if ("http"
                                                                        .equals(
                                                                                incoming.getURI()
                                                                                        .getScheme())
                                                                && !(publicOrigin.startsWith(
                                                                                "https://")
                                                                        && publicOrigin.equals(
                                                                                incoming.getHeaders()
                                                                                        .getOrigin())))
                                                            cookie =
                                                                    cookie.replaceAll(
                                                                            "(?i);\\s*Secure", "");
                                                        out.getHeaders().add("Set-Cookie", cookie);
                                                    }
                                                    return out.writeWith(
                                                            response.bodyToFlux(
                                                                    org.springframework.core.io
                                                                            .buffer.DataBuffer
                                                                            .class));
                                                }))
                .onErrorResume(
                        ex -> {
                            if (ex instanceof ResponseStatusException) return Mono.error(ex);
                            if (exchange.getResponse().isCommitted()) return Mono.error(ex);
                            exchange.getResponse().setStatusCode(HttpStatus.BAD_GATEWAY);
                            return exchange.getResponse().setComplete();
                        });
    }
}
