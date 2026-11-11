package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.*;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.net.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

class JwksIdentityTest {
    static String sign(RSAKey key, String issuer, String audience) throws Exception {
        var jwt =
                new SignedJWT(
                        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),
                        new JWTClaimsSet.Builder()
                                .issuer(issuer)
                                .audience(audience)
                                .subject("alice")
                                .claim("org", "tenant-a")
                                .claim("permissions", List.of("runs:read", "runs:execute"))
                                .expirationTime(new Date(System.currentTimeMillis() + 60000))
                                .build());
        jwt.sign(new RSASSASigner(key));
        return "Bearer " + jwt.serialize();
    }

    @Test
    void validatesRemoteKeysAndRefreshesRotatedKidWithoutAcceptingOtherAlgorithms()
            throws Exception {
        var first = new RSAKeyGenerator(2048).keyID("first").generate();
        var second = new RSAKeyGenerator(2048).keyID("rotated").generate();
        var keys = new AtomicReference<>(new JWKSet(first.toPublicJWK()).toString());
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/jwks",
                exchange -> {
                    byte[] body = keys.get().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        server.start();
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var security =
                    new SessionSecurity(
                            f.db,
                            new ObjectMapper(),
                            true,
                            "",
                            "idp-fixture",
                            "stream-agent",
                            "http://127.0.0.1:" + server.getAddress().getPort() + "/jwks",
                            "org",
                            "permissions");
            assertEquals(
                    "tenant-a",
                    security.verify(sign(first, "idp-fixture", "stream-agent")).tenant());
            keys.set(new JWKSet(second.toPublicJWK()).toString());
            assertTrue(
                    security.verify(sign(second, "idp-fixture", "stream-agent"))
                            .permissions()
                            .contains("runs:execute"));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> security.verify(sign(second, "wrong", "stream-agent")));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> security.verify(sign(second, "idp-fixture", "wrong")));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () ->
                            security.verify(
                                    SessionSecurityTest.token(
                                            "tenant-a",
                                            "alice",
                                            "runs:read",
                                            "idp-fixture",
                                            "stream-agent",
                                            System.currentTimeMillis() + 60000)));
        } finally {
            server.stop(0);
        }
    }
}
