package org.streamagent.gateway.http;

import org.springframework.web.bind.annotation.*;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.infrastructure.transport.TransportSettings;

import java.util.Map;

@RestController
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
public class ModelInfoController {
    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.security.SessionSecurity security;

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.security.UserLogins logins;

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.routing.CapabilityGaps gaps;

    @org.springframework.beans.factory.annotation.Value("${agent.account.channels.enabled:false}")
    private boolean channels;

    @org.springframework.beans.factory.annotation.Value("${agent.account.channels.web-channel:web}")
    private String webChannel;

    @jakarta.annotation.PostConstruct
    void validateChannel() {
        if (!webChannel.matches("[A-Za-z][A-Za-z0-9_-]{0,31}"))
            throw new IllegalArgumentException("invalid web channel identifier");
    }

    private final TransportSettings transport;
    private final ModelSettings settings;

    public ModelInfoController(ModelSettings settings, TransportSettings transport) {
        this.transport = transport;
        this.settings = settings;
    }

    @GetMapping("/api/config")
    Map<String, Object> config() {
        var clientTransport = new java.util.LinkedHashMap<String, Object>(transport.clientConfig());
        clientTransport.put("account_channel", webChannel);
        var config =
                new java.util.LinkedHashMap<String, Object>(
                        Map.of(
                                "account_channels",
                                channels && security.enabled(),
                                "account_history",
                                security.enabled(),
                                "auth_required",
                                security.enabled(),
                                "user_login",
                                Map.of(
                                        "enabled",
                                        logins.enabled(),
                                        "externalJwt",
                                        security.externalEnabled(),
                                        "oidc",
                                        logins.oidcEnabled()),
                                "mode",
                                settings.getMode(),
                                "server_tts",
                                settings.getMode().equals("compatible") && settings.isTtsEnabled(),
                                "audio_sample_rate",
                                24000,
                                "audio_protocol_version",
                                2,
                                "replay_enabled",
                                true,
                                "transport",
                                clientTransport));
        config.put("capability_gaps_enabled", gaps.enabled());
        return config;
    }
}
