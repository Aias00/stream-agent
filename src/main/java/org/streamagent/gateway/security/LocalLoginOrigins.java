package org.streamagent.gateway.security;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.streamagent.infrastructure.transport.LoopbackOrigins;

/** Native account login uses the same loopback checks as the independent admin policy. */
@Component
public final class LocalLoginOrigins {
    private final LoopbackOrigins origins;
    public LocalLoginOrigins(@Value("${agent.login.local-origins:}") String configured){origins=new LoopbackOrigins(configured);}
    public boolean allows(ServerHttpRequest request){return origins.allows(request);}
}
