package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.domain.tools.ResultValidator;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

class SessionSecurityTest {
    @Test
    void databaseFailureDuringLocalIdentityVerificationIsNotAnInvalidCredential() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var security =
                    new SessionSecurity(
                            f.db, new ObjectMapper(), true, SECRET, "test-issuer", "test-app");
            var local = org.mockito.Mockito.mock(org.streamagent.domain.security.UserLogins.class);
            var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
            beans.registerSingleton("local", local);
            org.springframework.test.util.ReflectionTestUtils.setField(
                    security,
                    "logins",
                    beans.getBeanProvider(org.streamagent.domain.security.UserLogins.class));
            org.mockito.Mockito.when(local.enabled()).thenReturn(true);
            var outage =
                    new org.springframework.jdbc.CannotGetJdbcConnectionException(
                            "fixture unavailable");
            org.mockito.Mockito.when(local.identity("sa_fixture")).thenThrow(outage);
            assertSame(
                    outage,
                    assertThrows(
                            org.springframework.jdbc.CannotGetJdbcConnectionException.class,
                            () -> security.verify("Bearer sa_fixture")));
            org.mockito.Mockito.doThrow(
                            new org.streamagent.domain.security.UserLogins.Rejected(
                                    401, "invalid_login"))
                    .when(local)
                    .identity("sa_fixture");
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> security.verify("Bearer sa_fixture"));
        }
    }

    static final String SECRET = "test-secret-at-least-thirty-two-bytes-long";

    static String token(
            String tenant, String user, String scope, String issuer, String audience, long expires)
            throws Exception {
        var claims =
                new JWTClaimsSet.Builder()
                        .issuer(issuer)
                        .audience(audience)
                        .subject(user)
                        .claim("tenant_id", tenant)
                        .claim("scope", scope)
                        .claim("display_name", "Alice")
                        .claim("locale", "zh-CN")
                        .claim("email", "must-not-enter-context@example.com")
                        .expirationTime(new Date(expires))
                        .build();
        var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        jwt.sign(new MACSigner(SECRET));
        return "Bearer " + jwt.serialize();
    }

    @Test
    void verifiesClaimsRejectsForgeryAndPersistsMinimalIdentity() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var security =
                    new SessionSecurity(
                            f.db, new ObjectMapper(), true, SECRET, "test-issuer", "test-app");
            String bearer =
                    token(
                            "tenant-a",
                            "alice",
                            "runs:execute runs:read tool:math_calculate",
                            "test-issuer",
                            "test-app",
                            System.currentTimeMillis() + 60000);
            var identity = security.verify(bearer);
            var c = f.store.create("stream_a");
            security.bind(c.session_id(), identity);
            assertEquals("tenant-a", security.identity(c.session_id()).tenant());
            assertTrue(security.allowsTool(c.session_id(), "math_calculate", false));
            assertFalse(security.allowsTool(c.session_id(), "memory_put", true));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> security.require(c.session_id(), "knowledge:write"));
            String context = security.context(c.session_id());
            assertTrue(context.contains("Alice"));
            assertTrue(context.contains("zh-CN"));
            assertFalse(context.contains("email"));
            assertFalse(context.contains("scope"));
            assertFalse(context.contains(bearer));
            for (String invalid :
                    List.of(
                            bearer.substring(0, bearer.length() - 8) + "abcdefgh",
                            token(
                                    "tenant-a",
                                    "alice",
                                    "runs:read",
                                    "wrong",
                                    "test-app",
                                    System.currentTimeMillis() + 60000),
                            token(
                                    "tenant-a",
                                    "alice",
                                    "runs:read",
                                    "test-issuer",
                                    "wrong",
                                    System.currentTimeMillis() + 60000),
                            token(
                                    "tenant-a",
                                    "alice",
                                    "runs:read",
                                    "test-issuer",
                                    "test-app",
                                    System.currentTimeMillis() - 1000)))
                assertThrows(DurableStore.ProtocolException.class, () -> security.verify(invalid));
            f.db.update(
                    "UPDATE agent_session SET identity_expires_at=0 WHERE session_id=?",
                    c.session_id());
            assertThrows(
                    DurableStore.ProtocolException.class, () -> security.identity(c.session_id()));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> security.identity(f.store.create("legacy").session_id()));
        }
    }

    @Test
    void validatesOutputSchemaAndRejectsUnboundedSchemas() throws Exception {
        var json = new ObjectMapper();
        var validator =
                new ResultValidator(
                        json.readTree(
                                "{\"type\":\"object\",\"properties\":{\"count\":{\"type\":\"integer\",\"minimum\":0}},\"required\":[\"count\"],\"additionalProperties\":false}"));
        assertEquals(2, validator.validate(Map.of("count", 2), json, 100).path("count").asInt());
        assertThrows(
                IllegalArgumentException.class,
                () -> validator.validate(Map.of("count", -1), json, 100));
        assertThrows(
                IllegalArgumentException.class,
                () -> validator.validate(Map.of("count", "wrong"), json, 100));
        assertThrows(
                IllegalArgumentException.class,
                () -> validator.validate(Map.of("count", 2, "secret", "unexpected"), json, 100));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new ResultValidator(
                                json.readTree(
                                        "{\"type\":\"object\",\"$ref\":\"https://external.invalid/schema\"}")));
    }
}
