package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import io.micrometer.core.instrument.MeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.streamagent.domain.model.Models;
import org.streamagent.infrastructure.persistence.DurableStore;

import reactor.core.publisher.*;

import java.util.*;

@org.springframework.test.annotation.DirtiesContext(
        classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:fallback-admission;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.redis.enabled=false",
            "agent.output.resilience.fallback-reads-per-second=2",
            "agent.output.resilience.fallback-burst=1",
            "agent.output.resilience.fallback-max-concurrent=1",
            "agent.output.resilience.retry-delay-ms=25"
        })
@Import(OutputFallbackIntegrationTest.Backend.class)
class OutputFallbackIntegrationTest {
    @TestConfiguration
    static class Backend {
        @Bean
        @Primary
        Models backend() {
            return new Models() {
                public Flux<String> chat(List<Message> messages) {
                    return Flux.just("bounded replay");
                }

                public Mono<String> transcribe(byte[] audio) {
                    return Mono.just("input");
                }

                public Flux<byte[]> synthesize(String text) {
                    return Flux.empty();
                }

                public String mode() {
                    return "test";
                }
            };
        }
    }

    @LocalServerPort int port;
    @Autowired DurableStore store;
    @Autowired MeterRegistry meters;

    @Test
    void databaseReadPressureDefersLiveSocketsAndEventuallyDeliversEveryEvent() throws Exception {
        try (var one = new WirePeer(port);
                var two = new WirePeer(port)) {
            one.text("one");
            two.text("two");
            one.await("generation.completed");
            two.await("generation.completed");
            for (var peer : List.of(one, two)) {
                var expected = store.events(peer.credentials.path("session_id").asText(), 0, 100);
                assertEquals(
                        expected.stream().map(e -> e.getServerSeq()).toList(),
                        peer.durable.stream().map(e -> e.path("server_seq").asLong()).toList());
                assertFalse(peer.closed.isDone());
                assertTrue(
                        peer.controls.stream()
                                .noneMatch(e -> e.path("type").asText().equals("recovery.error")));
            }
            assertTrue(
                    meters.counter("agent.output.fallback.requests", "outcome", "deferred").count()
                            > 0);
        }
    }
}
