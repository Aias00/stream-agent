package org.streamagent.domain.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.*;

import java.net.URI;
import java.util.Set;

@ConfigurationProperties("agent.oidc")
public record OidcSettings(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("") String issuer,
        @DefaultValue("") String authorizationUri,
        @DefaultValue("") String tokenUri,
        @DefaultValue("") String jwkSetUri,
        @DefaultValue("") String clientId,
        @DefaultValue("") String clientSecret,
        @DefaultValue("client_secret_basic") String clientAuthentication) {
    @ConstructorBinding
    public OidcSettings {
        if (!Set.of("client_secret_basic", "none").contains(clientAuthentication))
            throw new IllegalArgumentException("unsupported OIDC client authentication");
        boolean configured =
                !issuer.isEmpty()
                        || !authorizationUri.isEmpty()
                        || !tokenUri.isEmpty()
                        || !jwkSetUri.isEmpty()
                        || !clientId.isEmpty()
                        || !clientSecret.isEmpty();
        if (enabled || configured) {
            endpoint(issuer);
            endpoint(authorizationUri);
            endpoint(tokenUri);
            endpoint(jwkSetUri);
            if (clientId.isBlank()
                    || clientId.length() > 256
                    || clientId.codePoints().anyMatch(Character::isISOControl)
                    || clientSecret.length() > 8192
                    || clientSecret.codePoints().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("invalid OIDC client credentials");
            if (clientAuthentication.equals("client_secret_basic") && clientSecret.isEmpty()
                    || clientAuthentication.equals("none") && !clientSecret.isEmpty())
                throw new IllegalArgumentException("OIDC client authentication mismatch");
        }
    }

    public OidcSettings() {
        this(false, "", "", "", "", "", "", "client_secret_basic");
    }

    public boolean configured() {
        return !issuer.isEmpty();
    }

    public String providerKey() {
        return configured() ? UserLogins.hash(issuer + "\0" + clientId) : "";
    }

    public String configurationKey(String origin) {
        return UserLogins.hash(
                providerKey()
                        + "\0"
                        + authorizationUri
                        + "\0"
                        + tokenUri
                        + "\0"
                        + jwkSetUri
                        + "\0"
                        + clientAuthentication
                        + "\0"
                        + origin);
    }

    private static void endpoint(String value) {
        var uri = URI.create(value);
        String host = uri.getHost();
        if (value.length() > 2048
                || host == null
                || uri.getUserInfo() != null
                || uri.getQuery() != null
                || uri.getFragment() != null
                || !("https".equals(uri.getScheme())
                        || "http".equals(uri.getScheme())
                                && Set.of("localhost", "127.0.0.1", "[::1]").contains(host)))
            throw new IllegalArgumentException(
                    "OIDC endpoints require HTTPS or loopback HTTP without query or fragment");
    }

    @Override
    public String toString() {
        return "OidcSettings[enabled=" + enabled + ", credentials redacted]";
    }
}
