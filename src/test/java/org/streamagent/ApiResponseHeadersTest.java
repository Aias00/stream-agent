package org.streamagent;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.Map;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:api-headers;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.auth.enabled=false",
            "agent.worker.poll-ms=600000",
            "agent.worker.drain-ms=0"
        })
class ApiResponseHeadersTest {
    @LocalServerPort int port;

    WebTestClient client() {
        return WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + port).build();
    }

    @Test
    void anonymousSessionCredentialsCannotBeCached() {
        client().post()
                .uri("/api/sessions")
                .bodyValue(Map.of("client_stream_id", "cache-check"))
                .exchange()
                .expectStatus()
                .isOk()
                .expectHeader()
                .valueEquals("Cache-Control", "no-store")
                .expectHeader()
                .valueEquals("Pragma", "no-cache")
                .expectHeader()
                .valueEquals("X-Content-Type-Options", "nosniff")
                .expectBody()
                .jsonPath("$.resume_token")
                .isNotEmpty();
    }

    @Test
    void routingAndBindingErrorsRetainApiCacheProtection() {
        client().get()
                .uri("/api/absent")
                .exchange()
                .expectStatus()
                .isNotFound()
                .expectHeader()
                .valueEquals("Cache-Control", "no-store");
        client().post()
                .uri("/api/sessions")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .bodyValue("{")
                .exchange()
                .expectStatus()
                .isBadRequest()
                .expectHeader()
                .valueEquals("Cache-Control", "no-store");
        client().get()
                .uri(java.net.URI.create("http://127.0.0.1:" + port + "/%61pi/absent"))
                .exchange()
                .expectStatus()
                .isNotFound()
                .expectHeader()
                .valueEquals("Cache-Control", "no-store");
    }
}
