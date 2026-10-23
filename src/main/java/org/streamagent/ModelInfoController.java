package org.streamagent;

import org.streamagent.model.Models;
import org.streamagent.model.ModelSettings;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
@org.streamagent.deployment.EnabledRole("gateway")
public class ModelInfoController {
    @org.springframework.beans.factory.annotation.Autowired private org.streamagent.security.SessionSecurity security;
    @org.springframework.beans.factory.annotation.Autowired private org.streamagent.security.UserLogins logins;
    private final Models models;
    private final TransportSettings transport;
    private final ModelSettings settings;
    public ModelInfoController(Models models, ModelSettings settings, TransportSettings transport) { this.transport=transport; this.models = models; this.settings = settings; }
    @GetMapping("/api/config") Map<String, Object> config() {
        return Map.of("auth_required",security.enabled(),"user_login",Map.of("enabled",logins.enabled(),"externalJwt",security.externalEnabled(),"oidc",logins.oidcEnabled()),"mode", models.mode(), "server_tts", models.mode().equals("compatible") && settings.isTtsEnabled(), "audio_sample_rate", 24000, "audio_protocol_version", 2, "replay_enabled", true, "transport",transport.clientConfig());
    }
}
