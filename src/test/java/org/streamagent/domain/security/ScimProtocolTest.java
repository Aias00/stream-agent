package org.streamagent.domain.security;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.*;

class ScimProtocolTest {
    static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();

    static ScimUsers.User old() {
        return new ScimUsers.User("id", "alice", "Alice", "external", true, "subject", 1, 1, 2);
    }

    static com.fasterxml.jackson.databind.JsonNode patch(Object... operations) {
        return JSON.valueToTree(
                Map.of("schemas", List.of(ScimProtocol.PATCH), "Operations", List.of(operations)));
    }

    @Test
    void patchesHandleCaseInsensitiveNamesObjectValuesAndOptionalRemoval() {
        var result =
                ScimProtocol.patch(
                        patch(
                                Map.of(
                                        "op",
                                        "RePlAcE",
                                        "value",
                                        Map.of("ACTIVE", false, "DisplayName", "Changed")),
                                Map.of("op", "remove", "path", "externalId")),
                        old());
        assertFalse(result.active());
        assertNull(result.externalId());
        assertEquals("Changed", result.displayName());
        assertEquals("subject", result.subject());
        result =
                ScimProtocol.patch(
                        patch(
                                Map.of("op", "remove", "path", "active"),
                                Map.of("op", "remove", "path", "displayName")),
                        old());
        assertTrue(result.active());
        assertEquals("alice", result.displayName());
    }

    @Test
    void invalidLaterOperationCannotMutateTheOriginalUserOrApplyRoleGrants() {
        var old = old();
        for (String path :
                List.of("roles", "password", "id", "meta", ScimProtocol.OIDC + ":subject")) {
            assertThrows(
                    ScimProtocol.Invalid.class,
                    () ->
                            ScimProtocol.patch(
                                    patch(
                                            Map.of(
                                                    "op", "replace", "path", "active", "value",
                                                    false),
                                            Map.of(
                                                    "op", "replace", "path", path, "value",
                                                    "other")),
                                    old));
            assertTrue(old.active());
            assertEquals(1, old.revision());
        }
    }

    @Test
    void strictJsonAndAttributeCaseDuplicatesAreRejected() {
        for (String value : List.of("{} {}", "{\"x\":1,\"x\":2}", "[]", "null"))
            assertThrows(
                    ScimProtocol.Invalid.class,
                    () -> ScimProtocol.parse(value.getBytes(StandardCharsets.UTF_8)));
        var value =
                JSON.valueToTree(
                        Map.of(
                                "schemas",
                                List.of(ScimProtocol.USER),
                                "userName",
                                "alice",
                                "USERNAME",
                                "bob"));
        assertThrows(ScimProtocol.Invalid.class, () -> ScimProtocol.draft(value, old()));
        var missing =
                JSON.valueToTree(
                        Map.of("schemas", List.of(ScimProtocol.USER), "userName", "alice"));
        assertThrows(ScimProtocol.Invalid.class, () -> ScimProtocol.draft(missing, old()));
    }

    @Test
    void equalityFiltersNeverPlaceValuesIntoSqlAndRejectUnsupportedExpressions() {
        var filter = ScimProtocol.filter("UsErNaMe EQ \"Alice' OR 1=1\"");
        assertFalse(filter.sql().contains("Alice"));
        assertFalse(filter.sql().contains("1=1"));
        assertEquals("alice' or 1=1", filter.values().getFirst());
        assertThrows(UnsupportedOperationException.class, () -> filter.values().add("injected"));
        assertEquals(List.of(0), ScimProtocol.filter("active eq false").values());
        for (String value :
                List.of(
                        "userName regex \"a\"",
                        "active eq \"false\"",
                        "userName eq true",
                        "active gt false",
                        "externalId eq \"a\" {}",
                        "x".repeat(1025)))
            assertEquals(
                    "invalidFilter",
                    assertThrows(ScimProtocol.Invalid.class, () -> ScimProtocol.filter(value))
                            .type);
    }

    @Test
    void grammarBoundsTypesAndMalformedValuesAreRejectedBeforeSql() {
        for (String value :
                List.of(
                        "not active eq true",
                        "active eq true or",
                        "(active eq true",
                        "active pr false",
                        "userName eq \"a\"or active pr",
                        "userName eq \"unterminated",
                        "unknown pr",
                        "meta.created co \"2026-01-01T00:00:00Z\"",
                        "meta.created gt \"2026-02-30T00:00:00Z\"",
                        "meta.created eq 123",
                        "userName eq \"\\uD800\"",
                        "active eq TRUE",
                        "(".repeat(17) + "active pr" + ")".repeat(17),
                        String.join(" or ", Collections.nCopies(33, "active pr"))))
            assertEquals(
                    "invalidFilter",
                    assertThrows(
                                    ScimProtocol.Invalid.class,
                                    () -> ScimProtocol.filter(value),
                                    value)
                            .type);
        assertDoesNotThrow(
                () -> ScimProtocol.filter("(".repeat(16) + "active pr" + ")".repeat(16)));
        assertDoesNotThrow(
                () ->
                        ScimProtocol.filter(
                                String.join(" or ", Collections.nCopies(32, "active pr"))));
    }

    @Test
    void etagsAreStrictAndPatchOperationCountIsBounded() {
        assertEquals(0, ScimProtocol.version(null));
        assertEquals(9, ScimProtocol.version(List.of("W/\"9\"")));
        assertEquals(0, ScimProtocol.version(List.of("*")));
        for (var values :
                List.of(
                        List.of("bad"),
                        List.of("W/\"0\""),
                        List.of("W/\"9223372036854775808\""),
                        List.of("W/\"1\"", "W/\"2\"")))
            assertThrows(ScimProtocol.Invalid.class, () -> ScimProtocol.version(values));
        var operations =
                Collections.nCopies(33, Map.of("op", "replace", "path", "active", "value", false));
        assertThrows(
                ScimProtocol.Invalid.class,
                () -> ScimProtocol.patch(patch(operations.toArray()), old()));
    }
}
