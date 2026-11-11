package org.streamagent;

import com.fasterxml.jackson.databind.*;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.Map;
import java.util.concurrent.*;

/** The same runnable SQLite mock backend documented for external business integrators. */
final class ReferenceBusinessFixture implements AutoCloseable {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String TOKEN = "reference-service-test-credential";
    final Path database;
    Process process;
    final String base;
    final boolean faults;

    ReferenceBusinessFixture() throws Exception {
        this(true);
    }

    ReferenceBusinessFixture(boolean faults) throws Exception {
        this.faults = faults;
        database = Files.createTempDirectory("business-reference-").resolve("business.sqlite3");
        base = "http://127.0.0.1:" + start(0);
    }

    private int start(int port) throws Exception {
        var builder =
                new ProcessBuilder(
                        "python3",
                        "-B",
                        Path.of("examples/business-reference/server.py")
                                .toAbsolutePath()
                                .toString(),
                        "--port",
                        String.valueOf(port),
                        "--database",
                        database.toString());
        if (faults) builder.command().add("--faults");
        builder.environment().put("REFERENCE_BUSINESS_SERVICE_TOKEN", TOKEN);
        builder.redirectError(ProcessBuilder.Redirect.INHERIT);
        process = builder.start();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            String ready;
            try {
                ready =
                        threads.submit(() -> process.inputReader().readLine())
                                .get(10, TimeUnit.SECONDS);
            } catch (Exception error) {
                process.destroyForcibly();
                throw error;
            }
            return JSON.readTree(ready).path("port").asInt();
        } catch (Exception error) {
            process.destroyForcibly();
            throw error;
        }
    }

    void restart() throws Exception {
        close();
        start(URI.create(base).getPort());
    }

    HttpResponse<String> prepare(
            String tenant, String user, String operation, String ticket, String note)
            throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            return http.send(
                    HttpRequest.newBuilder(URI.create(base + "/operations/prepare"))
                            .timeout(java.time.Duration.ofSeconds(3))
                            .header("Authorization", "Bearer " + TOKEN)
                            .header("X-Business-Tenant", tenant)
                            .header("X-Business-User", user)
                            .header("Content-Type", "application/json")
                            .POST(
                                    HttpRequest.BodyPublishers.ofString(
                                            JSON.writeValueAsString(
                                                    Map.of(
                                                            "operation_id",
                                                            operation,
                                                            "ticket_id",
                                                            ticket,
                                                            "note",
                                                            note))))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }

    HttpResponse<String> prepareScenario(String tenant, String user, Map<String, ?> body)
            throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            return http.send(
                    HttpRequest.newBuilder(URI.create(base + "/scenarios/prepare"))
                            .timeout(java.time.Duration.ofSeconds(3))
                            .header("Authorization", "Bearer " + TOKEN)
                            .header("X-Business-Tenant", tenant)
                            .header("X-Business-User", user)
                            .header("Content-Type", "application/json")
                            .POST(
                                    HttpRequest.BodyPublishers.ofString(
                                            JSON.writeValueAsString(body)))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }

    JsonNode state() throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            return JSON.readTree(
                    http.send(
                                    HttpRequest.newBuilder(URI.create(base + "/__fixture/state"))
                                            .timeout(java.time.Duration.ofSeconds(3))
                                            .header("Authorization", "Bearer " + TOKEN)
                                            .GET()
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString())
                            .body());
        }
    }

    @Override
    public void close() {
        process.destroy();
        try {
            if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }
}
