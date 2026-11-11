package org.streamagent.domain.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.*;

import java.net.URI;
import java.util.Set;

@ConfigurationProperties("agent.login")
public record UserLoginSettings(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("true") boolean cookieSecure,
        @DefaultValue("") String publicOrigin,
        @DefaultValue("900000") long accessTtlMs,
        @DefaultValue("28800000") long sessionTtlMs,
        @DefaultValue("4") int hashConcurrency,
        @DefaultValue("12") int attemptsPerAccount,
        @DefaultValue("120") int attemptsPerAddress,
        @DefaultValue("64") int maxActiveTokens,
        @DefaultValue("32") int maxActiveSessions) {
    @ConstructorBinding
    public UserLoginSettings {
        if (accessTtlMs < 30000
                || accessTtlMs > 3600000
                || sessionTtlMs < accessTtlMs
                || sessionTtlMs > 86400000
                || hashConcurrency < 1
                || hashConcurrency > 32
                || attemptsPerAccount < 2
                || attemptsPerAccount > 1000
                || attemptsPerAddress < 2
                || attemptsPerAddress > 10000
                || maxActiveTokens < 2
                || maxActiveTokens > 1024
                || maxActiveSessions < 1
                || maxActiveSessions > 1024)
            throw new IllegalArgumentException("invalid user login limits");
        if (publicOrigin == null) publicOrigin = "";
        if (!publicOrigin.isEmpty()) {
            var uri = URI.create(publicOrigin);
            if (!Set.of("https", "http").contains(uri.getScheme())
                    || uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getQuery() != null
                    || uri.getFragment() != null
                    || uri.getPath() != null && !uri.getPath().isEmpty())
                throw new IllegalArgumentException(
                        "login origin must be an exact origin without a path");
            if (cookieSecure && !uri.getScheme().equals("https"))
                throw new IllegalArgumentException("secure login requires HTTPS origin");
        }
        if (enabled && cookieSecure && publicOrigin.isEmpty())
            throw new IllegalArgumentException("secure login requires public origin");
    }

    public UserLoginSettings() {
        this(false, true, "", 900000, 28800000, 4, 12, 120);
    }

    public UserLoginSettings(
            boolean enabled,
            boolean cookieSecure,
            String publicOrigin,
            long accessTtlMs,
            long sessionTtlMs,
            int hashConcurrency,
            int attemptsPerAccount,
            int attemptsPerAddress,
            int maxActiveTokens) {
        this(
                enabled,
                cookieSecure,
                publicOrigin,
                accessTtlMs,
                sessionTtlMs,
                hashConcurrency,
                attemptsPerAccount,
                attemptsPerAddress,
                maxActiveTokens,
                32);
    }

    public UserLoginSettings(
            boolean enabled,
            boolean cookieSecure,
            String publicOrigin,
            long accessTtlMs,
            long sessionTtlMs,
            int hashConcurrency,
            int attemptsPerAccount,
            int attemptsPerAddress) {
        this(
                enabled,
                cookieSecure,
                publicOrigin,
                accessTtlMs,
                sessionTtlMs,
                hashConcurrency,
                attemptsPerAccount,
                attemptsPerAddress,
                64);
    }
}
