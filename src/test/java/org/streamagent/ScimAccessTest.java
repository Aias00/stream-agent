package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.access.ApiAccess;
import org.streamagent.domain.security.*;

import java.util.*;

class ScimAccessTest {
    @Test
    void configuredMachineCredentialsCannotAuthorizeReservedTenantNamespaces() {
        var login = new UserLoginSettings(true, false, "", 30000, 60000, 4, 12, 120);
        var oidc =
                new OidcSettings(
                        true,
                        "https://issuer.example",
                        "https://issuer.example/authorize",
                        "https://issuer.example/token",
                        "https://issuer.example/jwks",
                        "test-client",
                        "test-secret",
                        "client_secret_basic");
        String credential = "s".repeat(43);
        var headers = List.of("Bearer " + credential);
        for (String tenant :
                List.of(
                        "api:alpha",
                        "API:ALPHA",
                        "api-control:catalog",
                        "Api-Control:catalog",
                        "ordinary-team")) {
            var configured =
                    new ScimSettings(
                            true,
                            List.of(
                                    new ScimSettings.Tenant(
                                            tenant,
                                            Set.of(ApiAccess.hash(credential)),
                                            Set.of("member"))));
            var access = new ScimAccess(configured, login, oidc);
            assertTrue(access.enabled());
            if (tenant.equals("ordinary-team"))
                assertEquals(tenant, access.authorize(tenant, headers).tenant());
            else
                assertEquals(
                        401,
                        assertThrows(
                                        ScimAccess.Rejected.class,
                                        () -> access.authorize(tenant, headers))
                                .status);
        }
    }
}
