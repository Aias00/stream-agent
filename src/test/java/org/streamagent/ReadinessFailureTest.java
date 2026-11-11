package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.*;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.sql.*;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = {Application.class, ReadinessFailureTest.FailureConfiguration.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:readiness-failure;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.auth.enabled=false",
            "agent.worker.poll-ms=600000",
            "agent.worker.drain-ms=0",
            "spring.datasource.hikari.maximum-pool-size=2",
            "spring.datasource.hikari.minimum-idle=1",
            "spring.datasource.hikari.connection-timeout=300",
            "spring.datasource.hikari.validation-timeout=250"
        })
class ReadinessFailureTest {
    @LocalServerPort int port;
    @Autowired DataSource source;
    @Autowired io.micrometer.core.instrument.MeterRegistry meters;

    static final class SwitchableDataSource extends DelegatingDataSource {
        final AtomicBoolean unavailable = new AtomicBoolean();

        SwitchableDataSource(DataSource target) {
            super(target);
        }

        private void check() throws SQLException {
            if (unavailable.get())
                throw new SQLException("fixture database unavailable; private connection detail");
        }

        @Override
        public Connection getConnection() throws SQLException {
            check();
            return super.getConnection();
        }

        @Override
        public Connection getConnection(String user, String password) throws SQLException {
            check();
            return super.getConnection(user, password);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FailureConfiguration {
        @Bean
        static BeanPostProcessor switchableConnections() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    return bean instanceof DataSource ds ? new SwitchableDataSource(ds) : bean;
                }
            };
        }
    }

    WebTestClient client() {
        return WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + port).build();
    }

    void awaitReady() throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            var response =
                    client().get()
                            .uri("/actuator/health/readiness")
                            .exchange()
                            .expectBody(String.class)
                            .returnResult();
            if (response.getStatus().value() == 200) return;
            Thread.sleep(50);
        }
        fail("readiness did not recover");
    }

    @Test
    void databaseOutageWithdrawsReadinessWithoutRestartingLiveProcess() throws Exception {
        var database = assertInstanceOf(SwitchableDataSource.class, source);
        awaitReady();
        try {
            database.unavailable.set(true);
            client().get()
                    .uri("/actuator/health/readiness")
                    .exchange()
                    .expectStatus()
                    .isEqualTo(503)
                    .expectBody()
                    .jsonPath("$.status")
                    .isEqualTo("DOWN")
                    .jsonPath("$.components")
                    .doesNotExist()
                    .jsonPath("$.details")
                    .doesNotExist();
            client().get()
                    .uri("/actuator/health/liveness")
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.status")
                    .isEqualTo("UP");
        } finally {
            database.unavailable.set(false);
        }
        awaitReady();
    }

    @Test
    void exhaustedPoolRejectsRequestsAndRecoversAfterConnectionsReturn() throws Exception {
        awaitReady();
        try (var first = source.getConnection();
                var second = source.getConnection()) {
            double rejected = meters.get("agent.database.unavailable.responses").counter().count();
            long started = System.nanoTime();
            client().get()
                    .uri("/actuator/health/readiness")
                    .exchange()
                    .expectStatus()
                    .isEqualTo(503);
            client().post()
                    .uri("/api/sessions")
                    .bodyValue(java.util.Map.of("client_stream_id", "pool-exhausted"))
                    .exchange()
                    .expectStatus()
                    .isEqualTo(503)
                    .expectHeader()
                    .valueEquals("Retry-After", "1")
                    .expectHeader()
                    .valueEquals("Cache-Control", "no-store")
                    .expectBody()
                    .jsonPath("$.error")
                    .isEqualTo("database_unavailable")
                    .jsonPath("$.message")
                    .doesNotExist()
                    .jsonPath("$.trace")
                    .doesNotExist();
            assertEquals(
                    rejected + 1,
                    meters.get("agent.database.unavailable.responses").counter().count());
            assertTrue(
                    System.nanoTime() - started < Duration.ofSeconds(4).toNanos(),
                    "pool exhaustion must not wait indefinitely");
            client().get().uri("/actuator/health/liveness").exchange().expectStatus().isOk();
        }
        awaitReady();
        client().post()
                .uri("/api/sessions")
                .bodyValue(java.util.Map.of("client_stream_id", "pool-recovered"))
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.session_id")
                .isNotEmpty();
    }
}
