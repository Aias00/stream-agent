package org.streamagent.gateway.admin;

import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.*;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.admin.AlertEvents;
import org.streamagent.domain.admin.AlertSettings;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Map;

@RestController
@EnabledRole("gateway")
public final class AlertWebhookController {
    private final AlertSettings settings;
    private final AlertEvents events;
    private final DatabaseTasks tasks;

    public AlertWebhookController(AlertSettings settings, AlertEvents events, DatabaseTasks tasks) {
        this.settings = settings;
        this.events = events;
        this.tasks = tasks;
    }

    @PostMapping("/internal/alerts/alertmanager")
    public Mono<Map<String, Integer>> receive(ServerHttpRequest request) {
        return tasks.call(
                        () -> {
                            authenticate(request);
                            return true;
                        })
                .flatMap(
                        ignored -> {
                            if (request.getHeaders().getContentLength() > settings.maxBodyBytes())
                                return Mono.error(
                                        new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE));
                            var type = request.getHeaders().getContentType();
                            if (type == null || !MediaType.APPLICATION_JSON.isCompatibleWith(type))
                                return Mono.error(
                                        new ResponseStatusException(
                                                HttpStatus.UNSUPPORTED_MEDIA_TYPE));
                            return DataBufferUtils.join(request.getBody(), settings.maxBodyBytes())
                                    .map(
                                            buffer -> {
                                                try {
                                                    byte[] raw =
                                                            new byte[buffer.readableByteCount()];
                                                    buffer.read(raw);
                                                    return raw;
                                                } finally {
                                                    DataBufferUtils.release(buffer);
                                                }
                                            })
                                    .defaultIfEmpty(new byte[0])
                                    .flatMap(
                                            raw ->
                                                    tasks.call(
                                                            () ->
                                                                    Map.of(
                                                                            "accepted",
                                                                            events.ingest(raw))));
                        })
                .onErrorMap(
                        DataBufferLimitException.class,
                        ex -> new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE));
    }

    private void authenticate(ServerHttpRequest request) {
        if (settings.webhookTokenFile().isBlank())
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var remote = request.getRemoteAddress();
        // Forwarded/X-Forwarded-For headers never grant access.
        if (!settings.allowNonLoopback()
                && (remote == null
                        || remote.getAddress() == null
                        || !remote.getAddress().isLoopbackAddress()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        byte[] expected;
        try (var input = Files.newInputStream(Path.of(settings.webhookTokenFile()))) {
            byte[] file = input.readNBytes(4097);
            if (file.length > 4096) throw new IOException("token file too large");
            expected =
                    new String(file, StandardCharsets.UTF_8)
                            .strip()
                            .getBytes(StandardCharsets.UTF_8);
            if (expected.length < 32) throw new IOException("token too short");
        } catch (IOException | RuntimeException unavailable) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "alert token unavailable");
        }
        String header = request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        byte[] supplied =
                header != null && header.startsWith("Bearer ")
                        ? header.substring(7).getBytes(StandardCharsets.UTF_8)
                        : new byte[0];
        // Hash both operands to a fixed length before constant-time comparison.
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            if (!MessageDigest.isEqual(digest.digest(expected), digest.digest(supplied)))
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Map<String, String>> invalid() {
        return ResponseEntity.badRequest().body(Map.of("error", "invalid_alert_webhook"));
    }
}
