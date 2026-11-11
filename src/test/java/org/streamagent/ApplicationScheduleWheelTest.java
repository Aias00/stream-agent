package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;

import java.util.*;
import java.util.concurrent.TimeUnit;

class ApplicationScheduleWheelTest {
    static ApplicationScheduleWheel wheel(ApplicationSchedules schedules) {
        return new ApplicationScheduleWheel(
                schedules, new SimpleMeterRegistry(), 10, 64, 100, 1000, 16);
    }

    static Map<String, Object> awaitClaim(ApplicationSchedules s, ApiAccess.Principal p)
            throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        do {
            var r = s.claim(p, List.of("process"));
            if (!r.containsKey("empty")) return r;
            Thread.sleep(20);
        } while (System.nanoTime() < end);
        fail("Timing wheel did not publish a ready task");
        return Map.of();
    }

    static ApplicationSchedules service(ApiPlatformTest.Fixture f) {
        var s = ApplicationSchedulesTest.service(f);
        ReflectionTestUtils.setField(s, "wheelEnabled", true);
        return s;
    }

    @ParameterizedTest
    @MethodSource("org.streamagent.ApiPlatformTest#databases")
    void twoWorkersPublishOneDurableReadyMarkerAndOneExecution(String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var p = f.access.authenticate(f.key("alpha").apiKey(), "schedules:execute");
            var s = service(f);
            s.save(
                    "alpha",
                    "job",
                    new ApplicationSchedules.Configuration(0, "process", "", "", true, 30, 0),
                    "admin");
            assertEquals(
                    true,
                    s.claim(p, List.of("process")).get("empty"),
                    "Claim must not bypass the timing wheel");
            var first = wheel(s);
            var second = wheel(s);
            try {
                first.start();
                second.start();
                var run = awaitClaim(s, p);
                assertNotNull(run.get("run_id"));
                assertEquals(true, s.claim(p, List.of("process")).get("empty"));
                assertEquals(
                        1,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_application_schedule_run",
                                Integer.class));
            } finally {
                first.stop();
                second.stop();
            }
        }
    }

    @ParameterizedTest
    @MethodSource("org.streamagent.ApiPlatformTest#databases")
    void pausedAndRescheduledCallbacksCannotMakeOldWorkReady(String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var s = service(f);
            var created =
                    s.save(
                            "alpha",
                            "job",
                            new ApplicationSchedules.Configuration(
                                    0, "process", "", "", true, 30, 0),
                            "admin");
            var old =
                    new ApplicationSchedules.Due(
                            "alpha", "job", 1, ((Number) created.get("next_run_at")).longValue());
            s.save(
                    "alpha",
                    "job",
                    new ApplicationSchedules.Configuration(
                            1, "process", "", "", false, 30, old.dueAt()),
                    "admin");
            assertEquals(-1L, (long) ReflectionTestUtils.invokeMethod(s, "markReady", old));
            s.save(
                    "alpha",
                    "job",
                    new ApplicationSchedules.Configuration(
                            2, "process", "", "", true, 30, System.currentTimeMillis() + 10000),
                    "admin");
            assertEquals(-1L, (long) ReflectionTestUtils.invokeMethod(s, "markReady", old));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_application_schedule_due", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("org.streamagent.ApiPlatformTest#databases")
    void restartedWheelRecoversOverdueTaskAndDoesNotCatchUpMissedPeriods(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var p = f.access.authenticate(f.key("alpha").apiKey(), "schedules:execute");
            var s = service(f);
            s.save(
                    "alpha",
                    "job",
                    new ApplicationSchedules.Configuration(
                            0, "process", "", "", true, 30, System.currentTimeMillis() + 300),
                    "admin");
            var first = wheel(s);
            first.start();
            first.stop();
            Thread.sleep(350);
            var recovered = wheel(s);
            try {
                recovered.start();
                var run = awaitClaim(s, p);
                s.updateRun(
                        p,
                        (String) run.get("run_id"),
                        (String) run.get("lease_token"),
                        false,
                        true,
                        "OK");
                assertEquals(true, s.claim(p, List.of("process")).get("empty"));
                assertEquals(
                        1,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_application_schedule_run",
                                Integer.class));
            } finally {
                recovered.stop();
            }
        }
    }

    @ParameterizedTest
    @MethodSource("org.streamagent.ApiPlatformTest#databases")
    void futureTaskCannotBeClaimedEarlyAndSmallWheelRefillsFromDatabase(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var p = f.access.authenticate(f.key("alpha").apiKey(), "schedules:execute");
            var s = service(f);
            long due = System.currentTimeMillis() + 500;
            s.save(
                    "alpha",
                    "first",
                    new ApplicationSchedules.Configuration(0, "process", "", "", true, 30, due),
                    "admin");
            s.save(
                    "alpha",
                    "second",
                    new ApplicationSchedules.Configuration(0, "process", "", "", true, 30, due),
                    "admin");
            assertEquals(
                    -1L,
                    (long)
                            ReflectionTestUtils.invokeMethod(
                                    s,
                                    "markReady",
                                    new ApplicationSchedules.Due("alpha", "first", 1, due)));
            var wheel =
                    new ApplicationScheduleWheel(
                            s, new SimpleMeterRegistry(), 10, 64, 100, 1000, 1);
            try {
                wheel.start();
                Thread.sleep(30);
                assertEquals(true, s.claim(p, List.of("process")).get("empty"));
                var first = awaitClaim(s, p);
                var second = awaitClaim(s, p);
                assertNotEquals(first.get("schedule_id"), second.get("schedule_id"));
                assertEquals(
                        2,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_application_schedule_run",
                                Integer.class));
            } finally {
                wheel.stop();
            }
        }
    }
}
