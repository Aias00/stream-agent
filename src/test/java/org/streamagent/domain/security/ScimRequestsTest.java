package org.streamagent.domain.security;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

class ScimRequestsTest {
    static final List<String> HEADERS = List.of("Bearer " + ScimAccessTest.FIRST);

    @Test
    void cancelledJdbcWorkRetainsItsPermitUntilTheWorkActuallyEnds() throws Exception {
        var requests = new ScimRequests(ScimAccessTest.access(), () -> 0L);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        var held = new ArrayList<reactor.core.Disposable>();
        var tasks = new DatabaseTasks();
        try {
            var active =
                    requests.call(
                                    "team",
                                    HEADERS,
                                    permit ->
                                            tasks.call(
                                                    () -> {
                                                        try {
                                                            return permit.run(
                                                                    () -> {
                                                                        entered.countDown();
                                                                        assertTrue(
                                                                                release.await(
                                                                                        5,
                                                                                        TimeUnit
                                                                                                .SECONDS));
                                                                        return true;
                                                                    });
                                                        } finally {
                                                            finished.countDown();
                                                        }
                                                    }))
                            .subscribe();
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                for (int i = 0; i < 7; i++)
                    held.add(requests.call("team", HEADERS, permit -> Mono.never()).subscribe());
                active.dispose();
                assertEquals(
                        503,
                        assertThrows(
                                        ScimProtocol.Invalid.class,
                                        () ->
                                                requests.call(
                                                                "team",
                                                                HEADERS,
                                                                permit -> Mono.just(true))
                                                        .block())
                                .status);
                release.countDown();
                assertTrue(finished.await(5, TimeUnit.SECONDS));
                assertEquals(
                        Boolean.TRUE,
                        requests.call("team", HEADERS, permit -> Mono.just(true)).block());
            } finally {
                release.countDown();
                active.dispose();
                held.forEach(reactor.core.Disposable::dispose);
            }
            for (int i = 0; i < 8; i++)
                held.add(requests.call("team", HEADERS, permit -> Mono.never()).subscribe());
            assertEquals(
                    503,
                    assertThrows(
                                    ScimProtocol.Invalid.class,
                                    () ->
                                            requests.call(
                                                            "team",
                                                            HEADERS,
                                                            permit -> Mono.just(true))
                                                    .block())
                            .status);
            held.forEach(reactor.core.Disposable::dispose);
        } finally {
            tasks.close();
        }
    }

    @Test
    void tenantAndGlobalFixedWindowsResetWithoutCreatingUnknownTenantBuckets() {
        var clock = new AtomicLong();
        var requests = new ScimRequests(ScimAccessTest.access(), clock::get);
        for (int i = 0; i < 60; i++)
            assertEquals(
                    Boolean.TRUE,
                    requests.call("team", HEADERS, permit -> Mono.just(true)).block());
        assertEquals(
                429,
                assertThrows(
                                ScimProtocol.Invalid.class,
                                () ->
                                        requests.call("team", HEADERS, permit -> Mono.just(true))
                                                .block())
                        .status);
        assertEquals(
                Boolean.TRUE,
                requests.call(
                                "other",
                                List.of("Bearer " + ScimAccessTest.OTHER),
                                permit -> Mono.just(true))
                        .block());
        clock.set(60_000_000_000L);
        assertEquals(
                Boolean.TRUE, requests.call("team", HEADERS, permit -> Mono.just(true)).block());
        var invalid = new ScimRequests(ScimAccessTest.access(), clock::get);
        for (int i = 0; i < 1200; i++)
            assertEquals(
                    401,
                    assertThrows(
                                    ScimAccess.Rejected.class,
                                    () ->
                                            invalid.call(
                                                            "unknown-" + UUID.randomUUID(),
                                                            List.of("Bearer invalid"),
                                                            permit -> Mono.just(true))
                                                    .block())
                            .status);
        assertEquals(
                429,
                assertThrows(
                                ScimProtocol.Invalid.class,
                                () ->
                                        invalid.call("team", HEADERS, permit -> Mono.just(true))
                                                .block())
                        .status);
        clock.addAndGet(60_000_000_000L);
        assertEquals(
                Boolean.TRUE, invalid.call("team", HEADERS, permit -> Mono.just(true)).block());
    }

    @Test
    void disabledAlwaysReturns404AndNeverSubscribesToTheOperation() {
        var requests =
                new ScimRequests(
                        new ScimAccess(
                                new ScimSettings(), new UserLoginSettings(), new OidcSettings()),
                        () -> 0L);
        for (int i = 0; i < 1201; i++)
            assertEquals(
                    404,
                    assertThrows(
                                    ScimAccess.Rejected.class,
                                    () ->
                                            requests.call(
                                                            "unknown",
                                                            null,
                                                            permit -> {
                                                                fail("disabled endpoint ran");
                                                                return Mono.just(true);
                                                            })
                                                    .block())
                            .status);
    }
}
