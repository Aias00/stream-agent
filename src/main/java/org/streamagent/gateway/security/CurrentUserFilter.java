package org.streamagent.gateway.security;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.*;
import org.springframework.http.server.PathContainer;
import org.springframework.stereotype.Component;
import org.springframework.web.server.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.persistence.DurableStore;

import reactor.core.publisher.Mono;

import java.util.*;

/**
 * A resume token grants session access only alongside a verified current login of the same owner.
 */
@Component
@EnabledRole("gateway")
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class CurrentUserFilter implements WebFilter {
    private final SessionSecurity security;
    private final DatabaseTasks tasks;

    public CurrentUserFilter(SessionSecurity security, DatabaseTasks tasks) {
        this.security = security;
        this.tasks = tasks;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (!security.enabled()) return chain.filter(exchange);
        var request = exchange.getRequest();
        var segments = new ArrayList<String>();
        // Use the router's decoded segments, including removal of matrix parameters.
        // Raw-prefix matching would miss routes such as /%61pi/sessions/id or sessions;x=1/id.
        for (var part : request.getPath().pathWithinApplication().elements())
            if (part instanceof PathContainer.PathSegment segment)
                segments.add(segment.valueToMatch());
        if (segments.size() < 2
                || !segments.get(0).equals("api")
                || !segments.get(1).equals("sessions")) return chain.filter(exchange);
        exchange.getResponse().getHeaders().setCacheControl("no-store");
        if (segments.size() < 3) return chain.filter(exchange);
        String session = segments.get(2);
        if (session.isEmpty() || session.contains("/") || session.contains("\\"))
            return Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        String resource =
                segments.size() == 3
                        ? ""
                        : "/" + String.join("/", segments.subList(3, segments.size()));
        HttpMethod method = request.getMethod();
        boolean refresh = resource.equals("/identity") && method == HttpMethod.POST;
        boolean owner =
                resource.equals("/owner")
                        && (method == HttpMethod.GET || method == HttpMethod.HEAD);
        var proofs = request.getHeaders().get("X-Identity-Token");
        if (proofs != null && proofs.size() != 1)
            return Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        String bearer = proofs == null ? null : proofs.getFirst();
        if (refresh && (bearer == null || bearer.isBlank()))
            bearer = request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        final String proof = bearer;
        String permission = permission(method, resource, refresh || owner);
        return tasks.call(
                        () -> {
                            SessionSecurity.Identity caller;
                            try {
                                caller =
                                        security.currentCaller(
                                                session, proof, null, refresh || owner);
                            } catch (DurableStore.ProtocolException ex) {
                                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
                            }
                            try {
                                security.requireCaller(
                                        session, caller, permission, refresh || owner);
                                return true;
                            } catch (DurableStore.ProtocolException ex) {
                                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
                            }
                        })
                .flatMap(ignored -> chain.filter(exchange));
    }

    private static String permission(HttpMethod method, String resource, boolean ownerOnly) {
        if (ownerOnly || resource.isEmpty() && method == HttpMethod.DELETE) return null;
        boolean read = method == HttpMethod.GET || method == HttpMethod.HEAD;
        if (resource.equals("/knowledge/search") && method == HttpMethod.POST)
            return "knowledge:read";
        if (resource.equals("/knowledge") || resource.startsWith("/knowledge/"))
            return read ? "knowledge:read" : "knowledge:write";
        if (resource.equals("/memory") || resource.startsWith("/memory/"))
            return read ? "memory:read" : "memory:write";
        if (resource.equals("/tenant-usage")) return "tenant:usage";
        return "runs:read";
    }
}
