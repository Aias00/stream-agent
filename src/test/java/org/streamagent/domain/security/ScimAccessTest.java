package org.streamagent.domain.security;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class ScimAccessTest {
    static final String FIRST = "a".repeat(43), ROTATED = "b".repeat(43), OTHER = "c".repeat(43);

    static ScimSettings.Tenant tenant(String id, String... tokens) {
        return new ScimSettings.Tenant(
                id,
                Arrays.stream(tokens)
                        .map(UserLogins::hash)
                        .collect(java.util.stream.Collectors.toSet()),
                Set.of("employee"));
    }

    static UserLoginSettings login() {
        return new UserLoginSettings(
                true, false, "http://localhost:8080", 900000, 28800000, 4, 12, 120);
    }

    static OidcSettings oidc() {
        return new OidcSettings(
                true,
                "https://id.example",
                "https://id.example/auth",
                "https://id.example/token",
                "https://id.example/keys",
                "client",
                "secret",
                "client_secret_basic");
    }

    static ScimAccess access() {
        return new ScimAccess(
                new ScimSettings(
                        true, List.of(tenant("team", FIRST, ROTATED), tenant("other", OTHER))),
                login(),
                oidc());
    }

    @Test
    void credentialsStayInTheirTenantAndRotationKeepsBothKeysValid() {
        var access = access();
        for (String token : List.of(FIRST, ROTATED)) {
            var grant = access.authorize("team", List.of("Bearer " + token));
            assertEquals("team", grant.tenant());
            assertEquals(Set.of("employee"), grant.roleIds());
            assertEquals(oidc().providerKey(), grant.providerKey());
            assertThrows(
                    UnsupportedOperationException.class,
                    () -> grant.roleIds().add("administrator"));
            assertEquals(
                    401,
                    assertThrows(
                                    ScimAccess.Rejected.class,
                                    () -> access.authorize("other", List.of("Bearer " + token)))
                            .status);
        }
        assertEquals("other", access.authorize("other", List.of("bearer " + OTHER)).tenant());
    }

    @Test
    void missingDuplicateMalformedAndUnknownCredentialsAllFailBeforeProvidingAGrant() {
        var access = access();
        for (var headers :
                List.of(
                        List.<String>of(),
                        List.of("Bearer " + FIRST, "Bearer " + FIRST),
                        List.of("Basic " + FIRST),
                        List.of("Bearer " + FIRST + " "),
                        List.of("Bearer " + FIRST + ", Bearer " + OTHER),
                        List.of("Bearer " + "d".repeat(43)),
                        List.of("Bearer " + "d".repeat(10000)))) {
            var rejected =
                    assertThrows(
                            ScimAccess.Rejected.class, () -> access.authorize("team", headers));
            assertEquals(401, rejected.status);
            assertEquals("SCIM access rejected", rejected.getMessage());
        }
        assertEquals(
                401,
                assertThrows(
                                ScimAccess.Rejected.class,
                                () -> access.authorize("unknown", List.of("Bearer " + FIRST)))
                        .status);
        assertEquals(
                401,
                assertThrows(ScimAccess.Rejected.class, () -> access.authorize("team", null))
                        .status);
    }

    @Test
    void disabledDefaultsExposeNoAuthenticationOracle() {
        var access =
                new ScimAccess(new ScimSettings(), new UserLoginSettings(), new OidcSettings());
        assertEquals(
                404,
                assertThrows(ScimAccess.Rejected.class, () -> access.authorize("team", null))
                        .status);
    }

    @Test
    void enabledRequiresBothIdentitySystems() {
        var settings = new ScimSettings(true, List.of(tenant("team", FIRST)));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ScimAccess(settings, new UserLoginSettings(), oidc()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ScimAccess(settings, login(), new OidcSettings()));
    }

    @Test
    void credentialsCannotBeSharedAcrossTenantsAndConfigurationIsBounded() {
        assertThrows(IllegalArgumentException.class, () -> new ScimSettings(true, List.of()));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new ScimSettings(
                                true, List.of(tenant("team", FIRST), tenant("other", FIRST))));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new ScimSettings(
                                true, List.of(tenant("team", FIRST), tenant("team", OTHER))));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ScimSettings.Tenant("team", Set.of(FIRST), Set.of("employee")));
        assertThrows(IllegalArgumentException.class, () -> tenant("team", FIRST, ROTATED, OTHER));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ScimSettings.Tenant("team", Set.of(UserLogins.hash(FIRST)), Set.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ScimSettings(false, Collections.nCopies(1001, tenant("team", FIRST))));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ScimSettings(false, List.of(), 0, 60, 1200));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ScimSettings(false, List.of(), 8, 60, 59));
    }

    @Test
    void configurationAndGrantsNeverPrintCredentialMaterial() {
        var tenant = tenant("team", FIRST);
        var settings = new ScimSettings(true, List.of(tenant));
        for (var value :
                List.of(
                        tenant.toString(),
                        settings.toString(),
                        access().authorize("team", List.of("Bearer " + FIRST)).toString())) {
            assertFalse(value.contains(FIRST));
            assertFalse(value.contains(UserLogins.hash(FIRST)));
            assertFalse(value.contains("team"));
        }
    }

    @Test
    void springBindingPreservesOperatorGrants() {
        var properties = new HashMap<String, String>();
        properties.put("agent.scim.enabled", "true");
        properties.put("agent.scim.tenants[0].id", "team");
        properties.put("agent.scim.tenants[0].token-hashes[0]", UserLogins.hash(FIRST));
        properties.put("agent.scim.tenants[0].role-ids[0]", "employee");
        var binder =
                new org.springframework.boot.context.properties.bind.Binder(
                        new org.springframework.boot.context.properties.source
                                .MapConfigurationPropertySource(properties));
        var settings =
                binder.bind(
                                "agent.scim",
                                org.springframework.boot.context.properties.bind.Bindable.of(
                                        ScimSettings.class))
                        .get();
        assertEquals(
                Set.of("employee"),
                new ScimAccess(settings, login(), oidc())
                        .authorize("team", List.of("Bearer " + FIRST))
                        .roleIds());
    }
}
