package org.streamagent.gateway.security;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.server.PathContainer;
import org.springframework.stereotype.Component;
import org.springframework.web.server.*;
import org.streamagent.bootstrap.deployment.EnabledRole;

import reactor.core.publisher.Mono;

/** API bodies can contain credentials and private data even when login is disabled. */
@Component
@EnabledRole("gateway")
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class ApiResponseHeaders implements WebFilter {
    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var first =
                exchange.getRequest().getPath().pathWithinApplication().elements().stream()
                        .filter(PathContainer.PathSegment.class::isInstance)
                        .map(PathContainer.PathSegment.class::cast)
                        .findFirst();
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        boolean mutableEntry =
                java.util.Set.of(
                                "/",
                                "/index.html",
                                "/chat-controller.js",
                                "/durable-client.js",
                                "/channel-transport.js",
                                "/client-ownership.js",
                                "/account-storage.js",
                                "/pcm-worklet.js")
                        .contains(path);
        if (mutableEntry || first.isPresent() && first.get().valueToMatch().equals("api")) {
            exchange.getResponse()
                    .beforeCommit(
                            () -> {
                                var headers = exchange.getResponse().getHeaders();
                                headers.setCacheControl("no-store");
                                headers.setPragma("no-cache");
                                headers.set("X-Content-Type-Options", "nosniff");
                                return Mono.empty();
                            });
        }
        return chain.filter(exchange);
    }
}
