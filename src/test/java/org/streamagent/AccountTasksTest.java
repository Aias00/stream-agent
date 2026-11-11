package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.security.AccountTasks;

import java.util.*;

class AccountTasksTest {
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> rows(Map<String, Object> p) {
        return (List<Map<String, Object>>) p.get("items");
    }

    @Test
    void tasksAreOwnedFilteredPagedAndExcludeApplicationSubjects() throws Exception {
        try (var x = new AccountConversationsTest.Fixture()) {
            var service = new AccountTasks(x.f.db, x.security, x.history);
            String alice = x.token("tenant", "alice"), bob = x.token("tenant", "bob");
            var a = x.create(alice);
            var b = x.create(bob);
            var api = x.create(alice);
            x.f.db.update(
                    "UPDATE agent_session SET execution_kind='API' WHERE session_id=?",
                    api.session_id());
            var binding =
                    x.f.store.attach(a.session_id(), a.resume_token(), a.client_stream_id(), 0);
            for (int i = 1; i <= 5; i++)
                x.f.store.accept(binding, DurableStoreTest.command(i, "message " + i));
            var other = x.f.store.attach(b.session_id(), b.resume_token(), b.client_stream_id(), 0);
            x.f.store.accept(other, DurableStoreTest.command(1, "private other"));
            var input =
                    x.f.store.attach(
                            api.session_id(), api.resume_token(), api.client_stream_id(), 0);
            x.f.store.accept(input, DurableStoreTest.command(1, "private app"));
            var seen = new HashSet<String>();
            String cursor = "";
            do {
                var page = service.list(alice, 2, cursor, "ALL");
                for (var row : rows(page)) {
                    assertTrue(seen.add((String) row.get("run_id")));
                    assertEquals(a.session_id(), row.get("session_id"));
                }
                cursor = (String) page.get("next_cursor");
            } while (!cursor.isEmpty());
            assertEquals(5, seen.size());
            assertEquals(1, rows(service.list(alice, 30, "", "ACTIVE")).size());
            assertEquals(1, rows(service.list(bob, 30, "", "ALL")).size());
            assertThrows(
                    IllegalArgumentException.class, () -> service.list(alice, 1000, "", "ALL"));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> service.list(alice, 30, "", "ALL' OR 1=1"));
        }
    }

    @Test
    void taskDetailActionsAreScopedToTheExactRunAndState() throws Exception {
        var database = new org.streamagent.gateway.http.DatabaseTasks();
        try (var x = new AccountConversationsTest.Fixture()) {
            var alice = x.token("tenant", "alice");
            var bob = x.token("tenant", "bob");
            var c = x.create(alice);
            var b = x.f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            var accepted = x.f.store.accept(b, DurableStoreTest.command(1, "detail input"));
            var api =
                    new org.streamagent.gateway.security.AccountConversationReads(
                            x.history, database, x.security, null, x.f.store, null, null, null);
            var detail =
                    (Map<?, ?>)
                            api.run(alice, c.session_id(), accepted.runId(), "task", 0, 100)
                                    .block();
            assertEquals("detail input", detail.get("input"));
            assertTrue(((List<?>) detail.get("actions")).contains("stop"));
            assertFalse(((List<?>) detail.get("actions")).contains("retry"));
            assertThrows(
                    Exception.class,
                    () -> api.run(bob, c.session_id(), accepted.runId(), "task", 0, 100).block());
            assertThrows(
                    Exception.class,
                    () ->
                            api.run(
                                            alice,
                                            c.session_id(),
                                            UUID.randomUUID().toString(),
                                            "task",
                                            0,
                                            100)
                                    .block());
            x.f.store.cancelApiTask(c.session_id(), accepted.runId());
            detail =
                    (Map<?, ?>)
                            api.run(alice, c.session_id(), accepted.runId(), "task", 0, 100)
                                    .block();
            assertTrue(((List<?>) detail.get("actions")).contains("retry"));
            assertFalse(((List<?>) detail.get("actions")).contains("stop"));
        } finally {
            database.close();
        }
    }
}
