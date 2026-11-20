package org.streamagent.gateway.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.streamagent.infrastructure.transport.LoginOriginPolicy;

/** Existing gateway bean for the shared browser transport policy. */
@Component
public final class LocalLoginOrigins extends LoginOriginPolicy {
    public LocalLoginOrigins(String configured) { super(configured); }

    @org.springframework.beans.factory.annotation.Autowired
    public LocalLoginOrigins(
            @Value("${agent.login.local-origins:}") String configured,
            @Value("${agent.login.tailscale-origins:}") String tailscale) {
        super(configured, tailscale);
    }
}
