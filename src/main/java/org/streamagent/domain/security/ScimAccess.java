package org.streamagent.domain.security;

import org.springframework.stereotype.Component;

import java.security.MessageDigest;
import java.util.*;

/** Separate machine credentials cannot become a browser identity or select another tenant. */
@Component
public final class ScimAccess {
    public static final class Rejected extends RuntimeException {
        public final int status;

        private Rejected(int status) {
            super("SCIM access rejected");
            this.status = status;
        }
    }

    public record Grant(String tenant, Set<String> roleIds, String providerKey) {
        public Grant {
            roleIds = Set.copyOf(roleIds);
        }

        @Override
        public String toString() {
            return "ScimGrant[redacted]";
        }
    }

    private final ScimSettings settings;
    private final String providerKey;

    public boolean enabled() {
        return settings.enabled();
    }

    ScimSettings settings() {
        return settings;
    }

    public ScimAccess(ScimSettings settings, UserLoginSettings login, OidcSettings oidc) {
        if (settings.enabled() && (!login.enabled() || !oidc.enabled()))
            throw new IllegalArgumentException("SCIM requires application login and OIDC");
        this.settings = settings;
        this.providerKey = oidc.providerKey();
    }

    /** Call before parsing bodies or accessing persistence; the path is never an authority. */
    public Grant authorize(String tenant, List<String> authorization) {
        if (!settings.enabled()) throw new Rejected(404);
        if (TenantNamespaces.reserved(tenant)) throw new Rejected(401);
        if (authorization == null || authorization.size() != 1) throw new Rejected(401);
        String header = authorization.getFirst();
        if (header == null || !header.matches("(?i:Bearer) [A-Za-z0-9_-]{43}"))
            throw new Rejected(401);
        byte[] supplied = HexFormat.of().parseHex(UserLogins.hash(header.substring(7)));
        ScimSettings.Tenant matched = null;
        // Visit every configured key, including the rotation key and unrelated tenants.
        for (var candidate : settings.tenants())
            for (String digest : candidate.tokenHashes()) {
                if (MessageDigest.isEqual(supplied, HexFormat.of().parseHex(digest)))
                    matched = candidate;
            }
        if (matched == null || !matched.id().equals(tenant)) throw new Rejected(401);
        return new Grant(matched.id(), matched.roleIds(), providerKey);
    }
}
