package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;

class DurableSequenceReuseTest {
    @Test
    void lockedSequencesAreReusedAndRollbackDoesNotLeakIntoNextTransaction() {
        try (var fixture = new DurableStoreTest.Fixture("h2")) {
            var db = spy(fixture.db);
            var store =
                    new DurableStore(
                            db,
                            new TransactionTemplate(
                                    new DataSourceTransactionManager(db.getDataSource())),
                            new ObjectMapper());
            var telemetry =
                    mock(org.streamagent.infrastructure.observability.ExecutionTelemetry.class);
            org.springframework.test.util.ReflectionTestUtils.setField(
                    store, "telemetry", telemetry);
            var session = store.create("reuse-test").session_id();
            clearInvocations(db);
            store.sessionTransaction(
                    session,
                    () -> {
                        assertEquals(1, store.append(session, event()).getServerSeq());
                        var next = store.append(session, event());
                        assertEquals(2, next.getServerSeq());
                        assertEquals(2, next.getBusinessSeq());
                        return null;
                    });
            verify(db, never())
                    .queryForObject(
                            "SELECT server_seq FROM agent_session WHERE session_id=?",
                            Long.class,
                            session);
            verify(db, never())
                    .queryForObject(
                            "SELECT business_seq FROM agent_session WHERE session_id=?",
                            Long.class,
                            session);
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            store.sessionTransaction(
                                    session,
                                    () -> {
                                        assertEquals(
                                                3, store.append(session, event()).getServerSeq());
                                        throw new IllegalStateException("rollback");
                                    }));
            store.sessionTransaction(
                    session,
                    () -> {
                        var next = store.append(session, event());
                        assertEquals(3, next.getServerSeq());
                        assertEquals(3, next.getBusinessSeq());
                        return null;
                    });
            assertEquals(3, store.events(session, 0, 10).size());
            verify(telemetry, times(4)).event("durable.sequence_reuse", "hit");
            verify(telemetry, never()).event("durable.sequence_reuse", "miss");
        }
    }

    private static ServerEvent.Builder event() {
        return ServerEvent.newBuilder().setType("text.final").setText("test");
    }
}
