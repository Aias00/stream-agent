package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.infrastructure.persistence.ToolLedger;

import java.util.concurrent.CancellationException;
import java.util.stream.Stream;

class ToolLedgerStoreTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void rollsBackDeduplicatesAndFencesToolResults(String backend) {
        try (var fixture = new DurableStoreTest.Fixture(backend)) {
            var store = fixture.store;
            var binding = DurableStoreTest.bind(store);
            String id = store.accept(binding, DurableStoreTest.command(1, "tools")).runId();
            var run = store.claim(id, "worker", 10000);
            var ledger = new ToolLedger(fixture.db, store);
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            store.transaction(
                                    () -> {
                                        ledger.start(
                                                run, 1, "call_1", "math_calculate", "{}", "schema");
                                        throw new IllegalStateException("rollback");
                                    }));
            assertTrue(ledger.calls(binding.sessionId(), id).isEmpty());
            var first = ledger.start(run, 1, "call_1", "math_calculate", "{}", "schema");
            assertFalse(first.cached());
            ledger.finish(run, first.id(), "COMPLETED", "{\"value\":42}", "");
            assertTrue(ledger.start(run, 1, "call_1", "math_calculate", "{}", "schema").cached());
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            ledger.start(
                                    run,
                                    1,
                                    "call_1",
                                    "math_calculate",
                                    "{\"different\":true}",
                                    "schema"));
            var pending = ledger.start(run, 2, "call_2", "math_calculate", "{}", "schema");
            fixture.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", id);
            store.recoverExpired();
            assertThrows(
                    CancellationException.class,
                    () -> ledger.finish(run, pending.id(), "COMPLETED", "{}", ""));
            assertEquals("UNKNOWN", ledger.calls(binding.sessionId(), id).get(1).get("status"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void deduplicatesEquivalentWritesWithinOneRun(String backend) {
        try (var fixture = new DurableStoreTest.Fixture(backend)) {
            var store = fixture.store;
            var binding = DurableStoreTest.bind(store);
            var run =
                    store.claim(
                            store.accept(binding, DurableStoreTest.command(1, "write")).runId(),
                            "worker",
                            10000);
            var ledger = new ToolLedger(fixture.db, store);
            var first =
                    ledger.start(
                            run, 1, "call_a", "write_fixture", "{\"a\":1,\"b\":2}", "schema", true);
            ledger.finish(run, first.id(), "COMPLETED", "{\"id\":42}", "");
            var duplicate =
                    ledger.start(
                            run,
                            2,
                            "call_b",
                            "write_fixture",
                            "{\"b\":2.0,\"a\":1.0}",
                            "schema",
                            true);
            assertTrue(duplicate.cached());
            assertEquals("{\"id\":42}", duplicate.result());
            assertEquals(
                    "deduplicated_write",
                    ledger.calls(binding.sessionId(), run.id()).get(1).get("error_code"));
            var uncertain =
                    ledger.start(run, 3, "call_c", "write_fixture", "{\"a\":3}", "schema", true);
            ledger.finish(run, uncertain.id(), "UNKNOWN", "{}", "timeout");
            assertThrows(
                    ToolLedger.UncertainOutcome.class,
                    () ->
                            ledger.start(
                                    run,
                                    4,
                                    "call_d",
                                    "write_fixture",
                                    "{\"a\":3}",
                                    "schema",
                                    true));
        }
    }
}
