package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.security.*;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

class AccountConversationsTest {
    static final class Fixture implements AutoCloseable {
        final DurableStoreTest.Fixture f = new DurableStoreTest.Fixture("h2");
        final SessionSecurity security =
                new SessionSecurity(
                        f.db,
                        new ObjectMapper(),
                        true,
                        SessionSecurityTest.SECRET,
                        "test-issuer",
                        "test-app");
        final AccountConversations history = new AccountConversations(f.db, f.store, security);

        String token(String tenant, String user) throws Exception {
            return SessionSecurityTest.token(
                    tenant,
                    user,
                    "runs:read runs:execute runs:cancel",
                    "test-issuer",
                    "test-app",
                    System.currentTimeMillis() + 3600000);
        }

        Fixture() {
            ReflectionTestUtils.setField(f.store, "security", security);
        }

        DurableStore.Credentials create(String bearer) {
            return f.store.create(UUID.randomUUID().toString(), security.verify(bearer), "default");
        }

        public void close() {
            f.close();
        }
    }

    @Test
    void historyIsOwnedPaginatedAndExcludesApplicationSessions() throws Exception {
        try (var x = new Fixture()) {
            String alice = x.token("tenant", "alice"),
                    bob = x.token("tenant", "bob"),
                    other = x.token("other", "alice");
            var c = x.create(alice);
            x.create(bob);
            var api = x.create(alice);
            x.f.db.update(
                    "UPDATE agent_session SET execution_kind='API' WHERE session_id=?",
                    api.session_id());
            var binding =
                    x.f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            for (int i = 1; i <= 35; i++)
                x.f.store.accept(binding, DurableStoreTest.command(i, "Message " + i));
            var list = x.history.list(alice, 30, "");
            assertEquals(1, ((List<?>) list.get("items")).size());
            var seen = new HashSet<String>();
            long before = Long.MAX_VALUE;
            do {
                var page = x.history.history(alice, c.session_id(), before, 7);
                for (var row : (List<Map<String, Object>>) page.get("runs"))
                    assertTrue(seen.add((String) row.get("run_id")));
                before = ((Number) page.get("next_before")).longValue();
            } while (before > 0);
            assertEquals(35, seen.size());
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> x.history.history(bob, c.session_id(), Long.MAX_VALUE, 20));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> x.history.history(other, c.session_id(), Long.MAX_VALUE, 20));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> x.history.history(alice, api.session_id(), Long.MAX_VALUE, 20));
            x.history.rename(alice, c.session_id(), "Shared title");
            assertEquals(
                    "Shared title",
                    ((List<Map<String, Object>>) x.history.list(alice, 30, "").get("items"))
                            .getFirst()
                            .get("title"));
        }
    }

    @Test
    void explicitRestoreFencesOldCapabilityIsRetrySafeAndDoesNotDuplicateRuns() throws Exception {
        try (var x = new Fixture()) {
            String alice = x.token("tenant", "alice");
            var c = x.create(alice);
            var binding =
                    x.f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            x.f.store.accept(binding, DurableStoreTest.command(1, "Keep this message"));
            long epoch =
                    ((Number)
                                    x.history
                                            .history(alice, c.session_id(), Long.MAX_VALUE, 20)
                                            .get("connection_epoch"))
                            .longValue();
            String token = UUID.randomUUID() + "-" + UUID.randomUUID(),
                    stream = UUID.randomUUID().toString();
            var restored = x.history.restore(alice, c.session_id(), stream, token, epoch);
            assertEquals(1, ((List<?>) restored.get("runs")).size());
            assertEquals(2L, ((Number) restored.get("expected_client_seq")).longValue());
            x.f.store.authenticate(c.session_id(), token, stream);
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () ->
                            x.f.store.authenticate(
                                    c.session_id(), c.resume_token(), c.client_stream_id()));
            long after =
                    x.f.db.queryForObject(
                            "SELECT connection_epoch FROM agent_session WHERE session_id=?",
                            Long.class,
                            c.session_id());
            x.history.restore(alice, c.session_id(), stream, token, epoch);
            assertEquals(
                    after,
                    x.f.db.queryForObject(
                            "SELECT connection_epoch FROM agent_session WHERE session_id=?",
                            Long.class,
                            c.session_id()));
            assertEquals(
                    1,
                    x.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run WHERE session_id=?",
                            Integer.class,
                            c.session_id()));
            assertThrows(
                    AccountConversations.RestoreConflict.class,
                    () ->
                            x.history.restore(
                                    alice,
                                    c.session_id(),
                                    "another",
                                    UUID.randomUUID() + "-" + UUID.randomUUID(),
                                    epoch));
            x.f.store.revoke(c.session_id());
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> x.history.restore(alice, c.session_id(), stream, token, after));
        }
    }

    @Test
    void readOnlyIdentityCannotTakeOverOrRename() throws Exception {
        try (var x = new Fixture()) {
            String alice = x.token("tenant", "alice");
            var c = x.create(alice);
            String read =
                    SessionSecurityTest.token(
                            "tenant",
                            "alice",
                            "runs:read",
                            "test-issuer",
                            "test-app",
                            System.currentTimeMillis() + 3600000);
            assertNotNull(x.history.history(read, c.session_id(), Long.MAX_VALUE, 20));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () ->
                            x.history.restore(
                                    read,
                                    c.session_id(),
                                    "read-only",
                                    UUID.randomUUID() + "-" + UUID.randomUUID(),
                                    0));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> x.history.rename(read, c.session_id(), "Read-only must not write"));
            x.f.store.authenticate(c.session_id(), c.resume_token(), c.client_stream_id());
        }
    }

    @Test
    void listCursorHasNoDuplicatesAndExpiredStoredIdentityCanBeRecoveredByCurrentOwner()
            throws Exception {
        try (var x = new Fixture()) {
            String alice = x.token("tenant", "alice");
            for (int i = 0; i < 5; i++) {
                var created = x.create(alice);
                x.history.rename(alice, created.session_id(), "Conversation " + i);
            }
            var seen = new HashSet<String>();
            String cursor = "";
            do {
                var page = x.history.list(alice, 2, cursor);
                for (var item : (List<Map<String, Object>>) page.get("items"))
                    assertTrue(seen.add((String) item.get("id")));
                cursor = (String) page.get("next_cursor");
            } while (!cursor.isEmpty());
            assertEquals(5, seen.size());
            String id = seen.iterator().next();
            x.f.db.update("UPDATE agent_session SET identity_expires_at=1 WHERE session_id=?", id);
            var page = x.history.history(alice, id, Long.MAX_VALUE, 20);
            x.history.restore(
                    alice,
                    id,
                    "new-device",
                    UUID.randomUUID() + "-" + UUID.randomUUID(),
                    ((Number) page.get("connection_epoch")).longValue());
            assertTrue(x.security.identity(id).expiresAt() > System.currentTimeMillis());
        }
    }
}
