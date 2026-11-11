package org.streamagent.gateway.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.streamagent.infrastructure.transport.LoopbackOrigins;

/** Native account login uses the same loopback checks as the independent admin policy. */
@Component
public final class LocalLoginOrigins {
    private final LoopbackOrigins origins;

    public LocalLoginOrigins(String configured) {
        this(configured, "");
    }

    @org.springframework.beans.factory.annotation.Autowired
    public LocalLoginOrigins(
            @Value("${agent.login.local-origins:}") String configured,
            @Value("${agent.login.tailscale-origins:}") String tailscale) {
        origins = new LoopbackOrigins(configured, tailscale);
    }

    public boolean allows(ServerHttpRequest request) {
        return org.streamagent.infrastructure.transport.PageLoginOrigins.http(request);
    }
}
