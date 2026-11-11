package org.streamagent.infrastructure.output;

import com.google.protobuf.ByteString;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import org.streamagent.proto.ServerEvent;

import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.core.retry.RetryPolicy;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.*;

import java.net.URI;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

/** Private immutable objects; event references retain the local backend's hash/length contract. */
public final class S3AudioStorage implements AudioStorage, AutoCloseable {
    private final AudioStorageSettings settings;
    private final S3Client client;
    private final DefaultCredentialsProvider credentials;
    private final Semaphore admission;
    private final MeterRegistry meters;

    public S3AudioStorage(AudioStorageSettings settings, MeterRegistry meters) {
        this.settings = settings;
        this.meters = meters;
        admission = new Semaphore(settings.maxConcurrent());
        credentials = DefaultCredentialsProvider.builder().build();
        try {
            client = build(settings, credentials);
        } catch (RuntimeException ex) {
            credentials.close();
            throw new IllegalStateException("audio object storage initialization failed");
        }
        if (meters != null)
            meters.gauge(
                    "agent.audio.storage.active",
                    admission,
                    value -> settings.maxConcurrent() - value.availablePermits());
    }

    // Wire-level tests use their own isolated credentials, never the developer's credential chain.
    S3AudioStorage(AudioStorageSettings settings, S3Client client, MeterRegistry meters) {
        this.settings = settings;
        this.client = client;
        this.meters = meters;
        credentials = null;
        admission = new Semaphore(settings.maxConcurrent());
    }

    static S3Client build(
            AudioStorageSettings settings,
            software.amazon.awssdk.auth.credentials.AwsCredentialsProvider credentials) {
        var builder =
                S3Client.builder()
                        .region(Region.of(settings.region()))
                        .credentialsProvider(credentials)
                        .serviceConfiguration(
                                S3Configuration.builder()
                                        .pathStyleAccessEnabled(settings.pathStyle())
                                        .chunkedEncodingEnabled(false)
                                        .build())
                        .httpClientBuilder(
                                ApacheHttpClient.builder()
                                        .maxConnections(settings.maxConcurrent())
                                        .connectionTimeout(
                                                Duration.ofMillis(settings.connectTimeoutMs()))
                                        .connectionAcquisitionTimeout(
                                                Duration.ofMillis(settings.connectTimeoutMs()))
                                        .socketTimeout(
                                                Duration.ofMillis(settings.attemptTimeoutMs())))
                        .overrideConfiguration(
                                c ->
                                        c.apiCallTimeout(
                                                        Duration.ofMillis(settings.callTimeoutMs()))
                                                .apiCallAttemptTimeout(
                                                        Duration.ofMillis(
                                                                settings.attemptTimeoutMs()))
                                                .retryPolicy(
                                                        RetryPolicy.builder()
                                                                .numRetries(1)
                                                                .build()));
        if (!settings.endpoint().isEmpty())
            builder.endpointOverride(URI.create(settings.endpoint()));
        return builder.build();
    }

    @Override
    public ServerEvent externalize(ServerEvent event) {
        if (event.getAudio().isEmpty()) return event;
        int length = event.getAudio().size();
        length(length);
        return execute(
                "put",
                () -> {
                    byte[] bytes = event.getAudio().toByteArray();
                    String hash = hash(bytes);
                    String ref = hash + ".pcm";
                    var request =
                            PutObjectRequest.builder()
                                    .bucket(settings.bucket())
                                    .key(settings.prefix() + ref)
                                    .ifNoneMatch("*")
                                    .contentType("application/octet-stream")
                                    .contentLength((long) length)
                                    .checksumSHA256(
                                            Base64.getEncoder()
                                                    .encodeToString(HexFormat.of().parseHex(hash)))
                                    .build();
                    try {
                        client.putObject(request, RequestBody.fromBytes(bytes));
                    } catch (S3Exception ex) {
                        if (ex.statusCode() != 412) throw ex;
                    }
                    // Also validate a pre-existing object: a hash-shaped key alone is not proof of
                    // its contents.
                    read(ref, hash, length);
                    return event.toBuilder()
                            .clearAudio()
                            .setAudioRef(ref)
                            .setAudioSha256(hash)
                            .setAudioLength(length)
                            .build();
                });
    }

    @Override
    public ServerEvent hydrate(ServerEvent event) {
        if (event.getAudioRef().isEmpty()) return event;
        if (!event.getAudioSha256().matches("[a-f0-9]{64}")
                || !event.getAudioRef().equals(event.getAudioSha256() + ".pcm"))
            throw new IllegalStateException("invalid audio reference");
        length(event.getAudioLength());
        return execute(
                "get",
                () ->
                        event.toBuilder()
                                .setAudio(
                                        ByteString.copyFrom(
                                                read(
                                                        event.getAudioRef(),
                                                        event.getAudioSha256(),
                                                        event.getAudioLength())))
                                .build());
    }

    private byte[] read(String ref, String hash, int length) {
        return client.getObject(
                GetObjectRequest.builder()
                        .bucket(settings.bucket())
                        .key(settings.prefix() + ref)
                        .build(),
                (response, stream) -> {
                    try {
                        // Reject lying Content-Length and never buffer more than the expected event
                        // bytes plus one.
                        if (response.contentLength() == null || response.contentLength() != length)
                            throw new IllegalStateException("audio size mismatch");
                        byte[] bytes = stream.readNBytes(length + 1);
                        if (bytes.length != length || !hash(bytes).equals(hash))
                            throw new IllegalStateException("audio integrity failure");
                        return bytes;
                    } catch (Exception ex) {
                        stream.abort();
                        throw ex;
                    }
                });
    }

    private void length(int length) {
        if (length < 1 || length > settings.maxBlobBytes())
            throw new IllegalStateException("audio object byte limit");
    }

    private <T> T execute(String operation, Supplier<T> action) {
        if (!admission.tryAcquire()) {
            count(operation, "rejected");
            throw new IllegalStateException("audio object storage busy");
        }
        var timer = meters == null ? null : Timer.start(meters);
        String outcome = "failure";
        try {
            var value = action.get();
            outcome = "success";
            return value;
        } catch (RuntimeException ex) {
            throw new IllegalStateException("audio object storage unavailable");
        } finally {
            admission.release();
            count(operation, outcome);
            if (timer != null)
                timer.stop(
                        meters.timer(
                                "agent.audio.storage.duration",
                                "operation",
                                operation,
                                "outcome",
                                outcome));
        }
    }

    private void count(String operation, String outcome) {
        if (meters != null)
            meters.counter(
                            "agent.audio.storage.requests",
                            "operation",
                            operation,
                            "outcome",
                            outcome)
                    .increment();
    }

    private static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception ex) {
            throw new IllegalStateException("audio digest unavailable");
        }
    }

    @Override
    public void close() {
        try {
            client.close();
        } finally {
            if (credentials != null) credentials.close();
        }
    }
}
