package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.streamagent.worker.tools.examples.ReferenceBusinessClient;

import java.net.URI;
import java.net.http.*;

@Tag("business-reference")
class ReferenceBusinessDiagnosticsTest {
    @Test
    @Tag("observability")
    @Tag("boundary")
    void diagnosticHistoryIsBoundedAndKeepsTheNewestRequests() throws Exception {
        var json = new ObjectMapper();
        try (var backend = new ReferenceBusinessFixture();
                var client =
                        new ReferenceBusinessClient(
                                backend.base, ReferenceBusinessFixture.TOKEN, json)) {
            for (int i = 0; i < 260; i++) {
                var caller =
                        ReferenceBusinessClientTest.caller(
                                "tenant-a", i == 259 ? "bob" : "alice", "read-" + i);
                // Check retention independently of transient failures in this read-only endpoint.
                // Preserve invocation identity and bound retries; never apply this to writes.
                for (int attempt = 0; ; attempt++)
                    try {
                        client.call(
                                caller,
                                "/knowledge/search",
                                json.createObjectNode().put("query", "help"),
                                false);
                        break;
                    } catch (java.io.IOException transientRead) {
                        if (attempt >= 2) throw transientRead;
                        Thread.sleep(10L * (attempt + 1));
                    }
            }
            var requests = backend.state().path("requests");
            assertEquals(256, requests.size());
            assertEquals("bob", requests.get(requests.size() - 1).path("user").asText());
        }
    }

    @Test
    @Tag("observability")
    @Tag("configuration")
    void normalExampleModeDoesNotExposeDiagnosticHistory() throws Exception {
        try (var backend = new ReferenceBusinessFixture(false);
                var http = HttpClient.newHttpClient()) {
            var response =
                    http.send(
                            HttpRequest.newBuilder(URI.create(backend.base + "/__fixture/state"))
                                    .header(
                                            "Authorization",
                                            "Bearer " + ReferenceBusinessFixture.TOKEN)
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.discarding());
            assertEquals(404, response.statusCode());
        }
    }
}
