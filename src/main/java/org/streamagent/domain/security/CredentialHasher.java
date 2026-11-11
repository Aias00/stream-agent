package org.streamagent.domain.security;

import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.Semaphore;

@Component
public class CredentialHasher {
    private static final String PREFIX = "{pbkdf2-sha256-v1}";
    private final Pbkdf2PasswordEncoder encoder =
            new Pbkdf2PasswordEncoder(
                    "",
                    16,
                    600000,
                    Pbkdf2PasswordEncoder.SecretKeyFactoryAlgorithm.PBKDF2WithHmacSHA256);
    private final Semaphore admission;
    private volatile String dummy;
    private final io.micrometer.core.instrument.MeterRegistry meters;
    private final java.util.Map<String, io.micrometer.core.instrument.Counter> rejected =
            new java.util.HashMap<>();
    private final java.util.Map<String, io.micrometer.core.instrument.Timer> durations =
            new java.util.HashMap<>();

    public CredentialHasher(UserLoginSettings settings) {
        this(settings, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public CredentialHasher(
            UserLoginSettings settings, io.micrometer.core.instrument.MeterRegistry meters) {
        this.meters = meters;
        admission = new Semaphore(settings.hashConcurrency());
        if (meters != null) {
            io.micrometer.core.instrument.Gauge.builder(
                            "agent.login.hash.active",
                            admission,
                            value -> settings.hashConcurrency() - value.availablePermits())
                    .register(meters);
            io.micrometer.core.instrument.Gauge.builder(
                            "agent.login.hash.capacity",
                            settings,
                            UserLoginSettings::hashConcurrency)
                    .register(meters);
            for (String operation : java.util.List.of("encode", "verify")) {
                rejected.put(
                        operation,
                        io.micrometer.core.instrument.Counter.builder("agent.login.hash.rejections")
                                .tag("operation", operation)
                                .register(meters));
                durations.put(
                        operation,
                        io.micrometer.core.instrument.Timer.builder("agent.login.hash.duration")
                                .tag("operation", operation)
                                .register(meters));
            }
        }
        if (settings.enabled())
            dummy = encoder.encode("not-an-account-password-" + java.util.UUID.randomUUID());
    }

    private <T> T hash(String operation, java.util.function.Supplier<T> action) {
        if (!admission.tryAcquire()) {
            if (meters != null) rejected.get(operation).increment();
            throw new UserLogins.Rejected(503, "login_busy");
        }
        long started = System.nanoTime();
        try {
            return action.get();
        } finally {
            admission.release();
            if (meters != null)
                durations
                        .get(operation)
                        .record(
                                System.nanoTime() - started,
                                java.util.concurrent.TimeUnit.NANOSECONDS);
        }
    }

    public static void validate(String password) {
        if (password == null
                || password.codePointCount(0, password.length()) < 10
                || password.codePointCount(0, password.length()) > 128
                || password.getBytes(StandardCharsets.UTF_8).length > 512
                || password.isBlank()
                || password.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException(
                    "password must contain 10 to 128 characters without control characters");
    }

    public String encode(String password) {
        validate(password);
        return hash("encode", () -> PREFIX + encoder.encode(password));
    }

    public boolean matches(String password, String stored) {
        if (password == null || password.getBytes(StandardCharsets.UTF_8).length > 512)
            return false;
        return hash(
                "verify",
                () -> {
                    if (dummy == null)
                        synchronized (this) {
                            if (dummy == null)
                                dummy =
                                        encoder.encode(
                                                "not-an-account-password-"
                                                        + java.util.UUID.randomUUID());
                        }
                    boolean supported =
                            stored != null
                                    && stored.startsWith(PREFIX)
                                    && stored.substring(PREFIX.length()).matches("[a-f0-9]{96}");
                    boolean matches =
                            encoder.matches(
                                    password,
                                    supported ? stored.substring(PREFIX.length()) : dummy);
                    return supported && matches;
                });
    }
}
