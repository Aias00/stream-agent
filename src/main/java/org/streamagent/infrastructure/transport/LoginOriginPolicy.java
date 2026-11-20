package org.streamagent.infrastructure.transport;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.streamagent.infrastructure.transport.LoopbackOrigins;

/** Native account login uses the same loopback checks as the independent admin policy. */
public class LoginOriginPolicy {
    private final LoopbackOrigins origins;

    public LoginOriginPolicy(String configured) {
        this(configured, "");
    }

    @org.springframework.beans.factory.annotation.Autowired
    public LoginOriginPolicy(
            @Value("${agent.login.local-origins:}") String configured,
            @Value("${agent.login.tailscale-origins:}") String tailscale) {
        origins = new LoopbackOrigins(configured, tailscale);
    }

    public boolean allows(ServerHttpRequest request) {
        return org.streamagent.infrastructure.transport.PageLoginOrigins.http(request);
    }
}
