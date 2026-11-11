package org.streamagent.domain.security;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.*;

class CredentialHasherTest {
    static final class Meters extends SimpleMeterRegistry implements AutoCloseable {}

    static final String PASSWORD = "long-enough-test-password";

    static UserLoginSettings settings() {
        return new UserLoginSettings(false, false, "", 30000, 60000, 1, 12, 120);
    }

    @Test
    void passwordPolicyAcceptsTenUnicodeCharactersAndRejectsShortOrInvalidValues() {
        assertDoesNotThrow(() -> CredentialHasher.validate("abcdefghij"));
        assertDoesNotThrow(() -> CredentialHasher.validate("\uD83D\uDE00".repeat(10)));
        assertThrows(IllegalArgumentException.class, () -> CredentialHasher.validate("abcdefghi"));
        assertThrows(
                IllegalArgumentException.class,
                () -> CredentialHasher.validate("\uD83D\uDE00".repeat(9)));
        assertThrows(
                IllegalArgumentException.class, () -> CredentialHasher.validate("x".repeat(129)));
        assertThrows(
                IllegalArgumentException.class, () -> CredentialHasher.validate("abcdefghij\n"));
        var hasher = new CredentialHasher(settings());
        String encoded = hasher.encode("fixture2024!");
        assertTrue(hasher.matches("fixture2024!", encoded));
        assertFalse(hasher.matches("fixture2024！", encoded));
    }

    @Test
    void saturationRejectsEncodeAndVerifyWithoutQueueingOrAddingIdentityLabels() throws Exception {
        try (var meters = new Meters();
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var hasher = new CredentialHasher(settings(), meters);
            var encoder = mock(Pbkdf2PasswordEncoder.class);
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            when(encoder.encode(any()))
                    .thenAnswer(
                            call -> {
                                entered.countDown();
                                assertTrue(release.await(5, TimeUnit.SECONDS));
                                return "fixture";
                            });
            ReflectionTestUtils.setField(hasher, "encoder", encoder);
            var active = threads.submit(() -> hasher.encode(PASSWORD));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertEquals(1, meters.get("agent.login.hash.active").gauge().value());
                for (boolean verify : new boolean[] {false, true}) {
                    var error =
                            assertThrows(
                                    UserLogins.Rejected.class,
                                    () -> {
                                        if (verify) hasher.matches(PASSWORD, null);
                                        else hasher.encode(PASSWORD);
                                    });
                    assertEquals(503, error.status);
                    assertEquals("login_busy", error.code);
                }
                assertEquals(
                        1,
                        meters.get("agent.login.hash.rejections")
                                .tag("operation", "encode")
                                .counter()
                                .count());
                assertEquals(
                        1,
                        meters.get("agent.login.hash.rejections")
                                .tag("operation", "verify")
                                .counter()
                                .count());
                verify(encoder, times(1)).encode(any());
                verify(encoder, never()).matches(any(), any());
            } finally {
                release.countDown();
            }
            active.get(5, TimeUnit.SECONDS);
            assertEquals(0, meters.get("agent.login.hash.active").gauge().value());
            assertEquals(
                    1,
                    meters.get("agent.login.hash.duration")
                            .tag("operation", "encode")
                            .timer()
                            .count());
            assertEquals(1, meters.get("agent.login.hash.capacity").gauge().value());
            for (var meter : meters.getMeters())
                assertTrue(
                        meter.getId().getTags().stream()
                                .allMatch(
                                        tag ->
                                                tag.getKey().equals("operation")
                                                        && java.util.Set.of("encode", "verify")
                                                                .contains(tag.getValue())));
        }
    }

    @Test
    void failedEncoderReleasesItsSlotAndRecordsTheAdmittedAttempt() {
        try (var meters = new Meters()) {
            var hasher = new CredentialHasher(settings(), meters);
            var encoder = mock(Pbkdf2PasswordEncoder.class);
            when(encoder.encode(any()))
                    .thenThrow(new IllegalStateException("fixture"))
                    .thenReturn("fixture");
            ReflectionTestUtils.setField(hasher, "encoder", encoder);
            assertThrows(IllegalStateException.class, () -> hasher.encode(PASSWORD));
            assertEquals(0, meters.get("agent.login.hash.active").gauge().value());
            assertNotNull(hasher.encode(PASSWORD));
            assertEquals(
                    2,
                    meters.get("agent.login.hash.duration")
                            .tag("operation", "encode")
                            .timer()
                            .count());
            assertEquals(
                    0,
                    meters.get("agent.login.hash.rejections")
                            .tag("operation", "encode")
                            .counter()
                            .count());
        }
    }

    @Test
    void realPasswordVerificationRetainsFormatAndUnknownAccountProtection() {
        try (var meters = new Meters()) {
            var hasher = new CredentialHasher(settings(), meters);
            String stored = hasher.encode(PASSWORD);
            assertTrue(stored.matches("\\{pbkdf2-sha256-v1}[a-f0-9]{96}"));
            assertTrue(hasher.matches(PASSWORD, stored));
            assertFalse(hasher.matches("wrong-password-value", stored));
            assertFalse(hasher.matches(PASSWORD, null));
            assertFalse(hasher.matches(PASSWORD, "damaged"));
            assertEquals(
                    4,
                    meters.get("agent.login.hash.duration")
                            .tag("operation", "verify")
                            .timer()
                            .count());
            assertEquals(0, meters.get("agent.login.hash.active").gauge().value());
        }
    }
}
