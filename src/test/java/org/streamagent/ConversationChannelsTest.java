package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.security.*;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

class ConversationChannelsTest {
    ConversationChannels channels(AccountConversationsTest.Fixture x) {
        return new ConversationChannels(
                x.f.db, x.f.store, x.security, mock(AudioStorage.class), 16, 32);
    }

    long epoch(Map<String, Object> open) {
        return ((Number) open.get("connection_epoch")).longValue();
    }

    DurableStore.Command text(String id, long seq, String text) {
        return new DurableStore.Command(id, seq, "text.submit", text, "", null);
    }

    @Test
    void multiDeviceMultiChannelDoesNotStealConnectionsAndUsesIndependentCursors()
            throws Exception {
        try (var x = new AccountConversationsTest.Fixture()) {
            String who = x.token("tenant", "alice");
            var session = x.create(who);
            var c = channels(x);
            long web = epoch(c.open(who, session.session_id(), "web", "same-device", List.of())),
                    voice =
                            epoch(
                                    c.open(
                                            who,
                                            session.session_id(),
                                            "voice",
                                            "same-device",
                                            List.of()));
            var a = c.subscribe(who, session.session_id(), "web", "same-device", web, 0);
            var b = c.subscribe(who, session.session_id(), "voice", "same-device", voice, 0);
            c.submit(
                    who,
                    session.session_id(),
                    "web",
                    "same-device",
                    web,
                    text("message-a", 1, "First input"));
            c.submit(
                    who,
                    session.session_id(),
                    "voice",
                    "same-device",
                    voice,
                    text("message-b", 1, "Second input"));
            var page = c.read(a, 0, 32);
            long cursor = ((Number) page.get("cursor")).longValue();
            assertTrue(cursor > 0);
            c.acknowledge(
                    who, session.session_id(), "web", "same-device", web, cursor, null, 0, false);
            assertEquals(
                    0,
                    x.f.db.queryForObject(
                            "SELECT last_ack_seq FROM agent_conversation_device WHERE"
                                    + " channel_id='voice'",
                            Long.class));
            assertEquals(cursor, ((Number) c.read(b, 0, 32).get("cursor")).longValue());
            c.open(who, session.session_id(), "web", "same-device", List.of());
            assertThrows(DurableStore.ProtocolException.class, () -> c.read(a, cursor, 32));
            assertNotNull(c.read(b, cursor, 32));
            assertEquals(
                    0,
                    x.f.db.queryForObject(
                            "SELECT connection_epoch FROM agent_session WHERE session_id=?",
                            Long.class,
                            session.session_id()));
        }
    }

    @Test
    void concurrentChannelsQueueInsteadOfCancellingAndRetriesDoNotDuplicateRuns() throws Exception {
        try (var x = new AccountConversationsTest.Fixture()) {
            String who = x.token("tenant", "alice");
            var session = x.create(who);
            var c = channels(x);
            long a = epoch(c.open(who, session.session_id(), "web", "desktop", List.of())),
                    b = epoch(c.open(who, session.session_id(), "web", "phone", List.of()));
            var first =
                    c.submit(
                            who,
                            session.session_id(),
                            "web",
                            "desktop",
                            a,
                            text("message-a", 1, "First"));
            var second =
                    c.submit(
                            who,
                            session.session_id(),
                            "web",
                            "phone",
                            b,
                            text("message-b", 1, "Second"));
            assertEquals("CREATED", x.f.store.run(first.runId()).status());
            assertEquals("CREATED", x.f.store.run(second.runId()).status());
            assertTrue(
                    c.submit(
                                    who,
                                    session.session_id(),
                                    "web",
                                    "desktop",
                                    a,
                                    text("message-a", 1, "First"))
                            .duplicate());
            assertEquals(2, x.f.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () ->
                            c.submit(
                                    who,
                                    session.session_id(),
                                    "web",
                                    "desktop",
                                    a,
                                    text("message-a", 1, "Changed")));
            assertNull(x.f.store.claim(second.runId(), UUID.randomUUID().toString(), 60000));
            var run = x.f.store.claim(first.runId(), UUID.randomUUID().toString(), 60000);
            assertNotNull(run);
            assertNull(x.f.store.claim(second.runId(), UUID.randomUUID().toString(), 60000));
            x.f.store.complete(run, "Answer one");
            assertNotNull(x.f.store.claim(second.runId(), UUID.randomUUID().toString(), 60000));
            var rerouted =
                    c.submit(
                            who,
                            session.session_id(),
                            "web",
                            "phone",
                            b,
                            text("message-a", 2, "First"));
            assertTrue(rerouted.duplicate());
            assertEquals(first.runId(), rerouted.runId());
            assertEquals(2, x.f.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
        }
    }

    @Test
    void playbackAndAudioAreIsolatedPerDeviceAndChannel() throws Exception {
        try (var x = new AccountConversationsTest.Fixture()) {
            String who = x.token("tenant", "alice");
            var session = x.create(who);
            var storage = mock(AudioStorage.class);
            when(storage.hydrate(any())).thenAnswer(call -> call.getArgument(0));
            var c = new ConversationChannels(x.f.db, x.f.store, x.security, storage, 16, 32);
            long web = epoch(c.open(who, session.session_id(), "web", "desktop", List.of())),
                    voice = epoch(c.open(who, session.session_id(), "voice", "desktop", List.of()));
            var accepted =
                    c.submit(
                            who,
                            session.session_id(),
                            "voice",
                            "desktop",
                            voice,
                            text("audio-origin", 1, "Speak"));
            x.f.store.sessionTransaction(
                    session.session_id(),
                    () ->
                            x.f.store.append(
                                    session.session_id(),
                                    org.streamagent.proto.ServerEvent.newBuilder()
                                            .setType("audio.chunk")
                                            .setGenerationId(accepted.runId())
                                            .setAudio(
                                                    com.google.protobuf.ByteString.copyFrom(
                                                            new byte[] {1, 2}))));
            var a = c.subscribe(who, session.session_id(), "web", "desktop", web, 0);
            var b = c.subscribe(who, session.session_id(), "voice", "desktop", voice, 0);
            var other = (List<?>) c.read(a, 0, 32).get("events");
            var origin = (List<?>) c.read(b, 0, 32).get("events");
            assertTrue(
                    other.stream()
                            .map(row -> (Map<?, ?>) row)
                            .anyMatch(
                                    row ->
                                            "audio.skipped".equals(row.get("type"))
                                                    && !row.containsKey("audio_base64")));
            assertTrue(
                    origin.stream()
                            .map(row -> (Map<?, ?>) row)
                            .anyMatch(
                                    row ->
                                            "audio.chunk".equals(row.get("type"))
                                                    && row.containsKey("audio_base64")));
            verify(storage, times(1)).hydrate(any());
        }
    }

    @Test
    void submittingIdentityIsFrozenAndAnotherDevicesExpiredSessionCannotBlockIt() throws Exception {
        try (var x = new AccountConversationsTest.Fixture()) {
            String
                    a =
                            SessionSecurityTest.token(
                                    "tenant",
                                    "alice",
                                    "runs:read runs:execute tool:clock_now",
                                    "test-issuer",
                                    "test-app",
                                    System.currentTimeMillis() + 3600000),
                    b =
                            SessionSecurityTest.token(
                                    "tenant",
                                    "alice",
                                    "runs:read runs:execute tool:math_calculate",
                                    "test-issuer",
                                    "test-app",
                                    System.currentTimeMillis() + 3600000);
            var session = x.create(a);
            var c = channels(x);
            long epoch = epoch(c.open(b, session.session_id(), "mobile", "phone", List.of()));
            var expired = x.security.verify(a);
            expired =
                    new SessionSecurity.Identity(
                            expired.tenant(),
                            expired.user(),
                            expired.permissions(),
                            expired.profile(),
                            1);
            x.f.db.update(
                    "UPDATE agent_session SET identity_expires_at=1,identity_json=? WHERE"
                            + " session_id=?",
                    new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(expired),
                    session.session_id());
            var accepted =
                    c.submit(
                            b,
                            session.session_id(),
                            "mobile",
                            "phone",
                            epoch,
                            text("fresh-owner", 1, "Fresh caller"));
            var run = x.f.store.run(accepted.runId());
            try (var scope = x.security.openRunPermissions(run)) {
                assertTrue(
                        x.security
                                .identity(session.session_id())
                                .permissions()
                                .contains("tool:math_calculate"));
                assertFalse(
                        x.security
                                .identity(session.session_id())
                                .permissions()
                                .contains("tool:clock_now"));
            }
            // Exercise the actual worker entry and renewal fences outside the model policy scope.
            run = x.f.store.claim(run.id(), "worker", 10000);
            assertNotNull(run);
            assertTrue(x.f.store.active(run));
            assertTrue(x.f.store.beginExecution(run));
            assertTrue(x.f.store.renew(run, 10000));
            try (var scope = x.security.openRunPermissions(run)) {
                assertTrue(x.f.store.active(run));
            }
            var caller = x.security.verify(b);
            var expiredCaller =
                    new SessionSecurity.Identity(
                            caller.tenant(),
                            caller.user(),
                            caller.permissions(),
                            caller.profile(),
                            1);
            var json = new com.fasterxml.jackson.databind.ObjectMapper();
            x.f.db.update(
                    "UPDATE agent_run SET caller_identity_json=? WHERE run_id=?",
                    json.writeValueAsString(expiredCaller),
                    run.id());
            assertFalse(x.f.store.active(run));
            assertFalse(x.f.store.renew(run, 10000));
            x.f.db.update(
                    "UPDATE agent_run SET caller_identity_json=? WHERE run_id=?",
                    json.writeValueAsString(caller),
                    run.id());
            assertTrue(x.f.store.active(run));
            x.f.db.update(
                    "UPDATE agent_session SET identity_expires_at=-1 WHERE session_id=?",
                    session.session_id());
            assertFalse(x.f.store.active(run));
            assertFalse(x.f.store.renew(run, 10000));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () ->
                            c.open(
                                    x.token("tenant", "bob"),
                                    session.session_id(),
                                    "web",
                                    "other",
                                    List.of()));
        }
    }
}
