package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.security.*;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

class AccountWorkItemsTest {
    @SuppressWarnings("unchecked")
    @Test
    void nativeGoalsGroupTurnsAndRetriesDoNotEndOnRunCompletionAndRemainIsolated()
            throws Exception {
        try (var x = new AccountConversationsTest.Fixture()) {
            var work = new AccountWorkItems(x.f.db, x.f.store, x.history, x.security);
            var factory = new StaticListableBeanFactory();
            factory.addBean("work", work);
            ReflectionTestUtils.setField(
                    x.f.store, "accountWorkItems", factory.getBeanProvider(AccountWorkItems.class));
            String alice = x.token("tenant", "alice"), bob = x.token("tenant", "bob");
            var c = x.create(alice);
            var binding =
                    x.f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            var command = DurableStoreTest.command(1, "Long-term goal");
            var first = x.f.store.accept(binding, command);
            assertTrue(x.f.store.accept(binding, command).duplicate());
            var goals = (List<Map<String, Object>>) work.list(alice, 20, "").get("items");
            assertEquals(1, goals.size());
            var goal = goals.getFirst();
            String id = (String) goal.get("id");
            assertNull(
                    x.f.db.queryForObject(
                            "SELECT client_id FROM agent_work_item WHERE work_id=?",
                            String.class,
                            id));
            assertTrue(((List<?>) work.list(bob, 20, "").get("items")).isEmpty());
            assertThrows(DurableStore.ProtocolException.class, () -> work.view(bob, id));
            var run = x.f.store.claim(first.runId(), "worker", 60000);
            x.f.store.complete(run, "first result");
            goal = work.view(alice, id);
            assertEquals("OPEN", goal.get("status"));
            assertEquals("IDLE", goal.get("stage"));
            var second = x.f.store.accept(binding, DurableStoreTest.command(2, "supplement"));
            x.f.store.cancelApiTask(c.session_id(), second.runId());
            var retried =
                    x.f.store.accept(
                            binding,
                            new DurableStore.Command(
                                    "retry-command", 3, "run.retry", "", second.runId(), null));
            run = x.f.store.claim(retried.runId(), "worker", 60000);
            x.f.store.complete(run, "final result");
            x.f.db.update(
                    "INSERT INTO"
                        + " agent_model_usage(call_id,run_id,session_id,execution_epoch,kind,estimated_input_tokens,reserved_tokens,created_at,actual_input_tokens,actual_output_tokens)"
                        + " VALUES(?,?,?,?,?,?,?,?,?,?)",
                    UUID.randomUUID().toString(),
                    first.runId(),
                    c.session_id(),
                    1,
                    "chat",
                    10,
                    20,
                    x.f.store.now(),
                    null,
                    null);
            x.f.db.update(
                    "INSERT INTO"
                        + " agent_model_usage(call_id,run_id,session_id,execution_epoch,kind,estimated_input_tokens,reserved_tokens,created_at,actual_input_tokens,actual_output_tokens)"
                        + " VALUES(?,?,?,?,?,?,?,?,?,?)",
                    UUID.randomUUID().toString(),
                    retried.runId(),
                    c.session_id(),
                    1,
                    "chat",
                    10,
                    20,
                    x.f.store.now(),
                    10,
                    20);
            goal = work.view(alice, id);
            var usage = (Map<String, Object>) goal.get("usage");
            assertEquals(2L, ((Number) usage.get("calls")).longValue());
            assertEquals(1L, ((Number) usage.get("missing_calls")).longValue());
            assertEquals(20L, ((Number) usage.get("known_output_tokens")).longValue());
            assertEquals(3, ((List<?>) goal.get("attempts")).size());
            assertEquals(
                    1,
                    x.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_account_work_run WHERE input_kind='RETRY'",
                            Integer.class));
            long revision = ((Number) goal.get("revision")).longValue();
            String tool = UUID.randomUUID().toString();
            x.f.db.update(
                    "INSERT INTO"
                        + " agent_tool_call(call_id,run_id,session_id,execution_epoch,ordinal,provider_call_id,tool_name,arguments_hash,schema_hash,is_write,status,result_json,created_at)"
                        + " VALUES(?,?,?,?,1,'fixture','write_fixture','args','schema',1,'UNKNOWN','{}',?)",
                    tool,
                    retried.runId(),
                    c.session_id(),
                    1,
                    x.f.store.now());
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> work.transition(alice, id, revision, "END"));
            x.f.db.update("UPDATE agent_tool_call SET status='COMPLETED' WHERE call_id=?", tool);
            goal = work.transition(alice, id, revision, "END");
            assertEquals("ENDED", goal.get("status"));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> work.transition(alice, id, revision, "END"));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () ->
                            x.f.store.accept(
                                    binding,
                                    DurableStoreTest.command(4, "cannot append ended goal")));
            assertEquals(
                    3,
                    x.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run WHERE session_id=?",
                            Integer.class,
                            c.session_id()));
            goal =
                    work.transition(
                            alice, id, ((Number) goal.get("revision")).longValue(), "REOPEN");
            assertEquals("OPEN", goal.get("status"));
            assertDoesNotThrow(
                    () ->
                            x.f.store.accept(
                                    binding,
                                    DurableStoreTest.command(4, "continue reopened goal")));
            goal = work.view(alice, id);
            long activeRevision = ((Number) goal.get("revision")).longValue();
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> work.transition(alice, id, activeRevision, "END"));
        }
    }
}
