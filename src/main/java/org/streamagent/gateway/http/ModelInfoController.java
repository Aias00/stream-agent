package org.streamagent.gateway.http;

import org.streamagent.infrastructure.transport.TransportSettings;

import org.streamagent.domain.model.ModelSettings;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
public class ModelInfoController {
    @org.springframework.beans.factory.annotation.Autowired private org.streamagent.domain.security.SessionSecurity security;
    @org.springframework.beans.factory.annotation.Autowired private org.streamagent.domain.security.UserLogins logins;
    private final TransportSettings transport;
    private final ModelSettings settings;
    public ModelInfoController(ModelSettings settings, TransportSettings transport) { this.transport=transport; this.settings = settings; }
    @GetMapping("/api/config") Map<String, Object> config() {
        return Map.of("auth_required",security.enabled(),"user_login",Map.of("enabled",logins.enabled(),"externalJwt",security.externalEnabled(),"oidc",logins.oidcEnabled()),"mode", settings.getMode(), "server_tts", settings.getMode().equals("compatible") && settings.isTtsEnabled(), "audio_sample_rate", 24000, "audio_protocol_version", 2, "replay_enabled", true, "transport",transport.clientConfig());
    }
}
