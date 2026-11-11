package org.streamagent.domain.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.streamagent.infrastructure.output.*;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;

import java.util.*;

/**
 * Device-local stream epochs/cursors and producer sequences; the conversation owns canonical input
 * order.
 */
@Service
public final class ConversationChannels {
    private final JdbcTemplate db;
    private final DurableStore store;
    private final SessionSecurity security;
    private final AudioStorage audio;
    private final int maxChannels, maxDevices;

    public ConversationChannels(
            JdbcTemplate db,
            DurableStore store,
            SessionSecurity security,
            AudioStorage audio,
            @Value("${agent.account.channels.max-channels:16}") int maxChannels,
            @Value("${agent.account.channels.max-devices:32}") int maxDevices) {
        if (maxChannels < 1 || maxChannels > 64 || maxDevices < 1 || maxDevices > 128)
            throw new IllegalArgumentException("invalid conversation channel limits");
        this.db = db;
        this.store = store;
        this.security = security;
        this.audio = audio;
        this.maxChannels = maxChannels;
        this.maxDevices = maxDevices;
    }

    public record Subscription(
            String session,
            String channel,
            String device,
            long epoch,
            SessionSecurity.Identity caller) {}

    private void identifiers(String channel, String device) {
        if (channel == null
                || !channel.matches("[A-Za-z][A-Za-z0-9_-]{0,31}")
                || device == null
                || !device.matches("[A-Za-z0-9_-]{1,64}"))
            throw new IllegalArgumentException("invalid channel/device identity");
    }

    private void owner(String id, SessionSecurity.Identity caller, String permission) {
        var rows =
                db.queryForList(
                        "SELECT agent_id FROM agent_session WHERE session_id=? AND tenant_id=? AND"
                                + " user_id=? AND execution_kind='CHAT' AND identity_expires_at>=0",
                        id,
                        caller.tenant(),
                        caller.user());
        if (rows.isEmpty()
                || !security.allowsAgent(caller, (String) rows.getFirst().get("agent_id")))
            throw SessionSecurity.denied();
        security.requireCaller(id, caller, permission, true);
    }

    private Map<String, Object> device(Subscription sub) {
        var rows =
                db.queryForList(
                        "SELECT * FROM agent_conversation_device WHERE session_id=? AND"
                                + " channel_id=? AND device_id=? FOR UPDATE",
                        sub.session(),
                        sub.channel(),
                        sub.device());
        if (rows.isEmpty()
                || !(Boolean.TRUE.equals(rows.getFirst().get("enabled"))
                        || rows.getFirst().get("enabled") instanceof Number active
                                && active.intValue() != 0)
                || ((Number) rows.getFirst().get("connection_epoch")).longValue() != sub.epoch())
            throw new DurableStore.ProtocolException("stale_channel_connection", 0);
        return rows.getFirst();
    }

    public Map<String, Object> open(
            String bearer, String id, String channel, String device, List<String> pending) {
        identifiers(channel, device);
        var caller = security.accountIdentity(bearer);
        var ids = pending == null ? List.<String>of() : List.copyOf(pending);
        if (ids.size() > 64
                || new HashSet<>(ids).size() != ids.size()
                || ids.stream().anyMatch(key -> !key.matches("[A-Za-z0-9_-]{1,64}")))
            throw new IllegalArgumentException("invalid pending receipts");
        return store.sessionTransaction(
                id,
                () -> {
                    owner(id, caller, "runs:read");
                    if (db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_conversation_channel WHERE"
                                            + " session_id=? AND channel_id=?",
                                    Integer.class,
                                    id,
                                    channel)
                            == 0) {
                        if (db.queryForObject(
                                        "SELECT COUNT(*) FROM agent_conversation_channel WHERE"
                                                + " session_id=?",
                                        Integer.class,
                                        id)
                                >= maxChannels) throw new ChannelCapacity();
                        db.update(
                                "INSERT INTO"
                                    + " agent_conversation_channel(session_id,channel_id,created_at)"
                                    + " VALUES(?,?,?)",
                                id,
                                channel,
                                store.now());
                    }
                    db.update(
                            "UPDATE agent_conversation_device SET enabled=FALSE WHERE session_id=?"
                                    + " AND channel_id=? AND updated_at<? AND lease_until<?",
                            id,
                            channel,
                            store.now() - 604800000L,
                            store.now());
                    var rows =
                            db.queryForList(
                                    "SELECT connection_epoch,input_seq,last_ack_seq,enabled FROM"
                                            + " agent_conversation_device WHERE session_id=? AND"
                                            + " channel_id=? AND device_id=? FOR UPDATE",
                                    id,
                                    channel,
                                    device);
                    long epoch = 1, input = 0, ack = 0;
                    if (rows.isEmpty()) {
                        if (db.queryForObject(
                                        "SELECT COUNT(*) FROM agent_conversation_device WHERE"
                                                + " session_id=? AND channel_id=? AND enabled=TRUE",
                                        Integer.class,
                                        id,
                                        channel)
                                >= maxDevices) throw new ChannelCapacity();
                        db.update(
                                "INSERT INTO"
                                    + " agent_conversation_device(session_id,channel_id,device_id,connection_epoch,updated_at,lease_until)"
                                    + " VALUES(?,?,?,1,?,?)",
                                id,
                                channel,
                                device,
                                store.now(),
                                store.now() + 60000);
                    } else {
                        if (!Boolean.TRUE.equals(rows.getFirst().get("enabled"))
                                && !(rows.getFirst().get("enabled") instanceof Number active
                                        && active.intValue() != 0)
                                && db.queryForObject(
                                                "SELECT COUNT(*) FROM agent_conversation_device"
                                                        + " WHERE session_id=? AND channel_id=? AND"
                                                        + " enabled=TRUE",
                                                Integer.class,
                                                id,
                                                channel)
                                        >= maxDevices) throw new ChannelCapacity();
                        epoch = ((Number) rows.getFirst().get("connection_epoch")).longValue() + 1;
                        input = ((Number) rows.getFirst().get("input_seq")).longValue();
                        ack = ((Number) rows.getFirst().get("last_ack_seq")).longValue();
                        db.update(
                                "UPDATE agent_conversation_device SET"
                                    + " enabled=TRUE,connection_epoch=?,updated_at=?,lease_until=?"
                                    + " WHERE session_id=? AND channel_id=? AND device_id=?",
                                epoch,
                                store.now(),
                                store.now() + 60000,
                                id,
                                channel,
                                device);
                    }
                    var accepted = new ArrayList<String>();
                    for (String key : ids)
                        if (db.queryForObject(
                                        "SELECT COUNT(*) FROM agent_command WHERE session_id=? AND"
                                                + " command_id=?",
                                        Integer.class,
                                        id,
                                        key)
                                > 0) accepted.add(key);
                    return Map.of(
                            "connection_epoch",
                            epoch,
                            "expected_client_seq",
                            input + 1,
                            "last_ack_seq",
                            ack,
                            "accepted_command_ids",
                            accepted);
                });
    }

    public Subscription subscribe(
            String bearer, String id, String channel, String device, long epoch, long after) {
        identifiers(channel, device);
        if (epoch < 1 || after < 0) throw new IllegalArgumentException("invalid channel cursor");
        var sub = new Subscription(id, channel, device, epoch, security.accountIdentity(bearer));
        return store.sessionTransaction(
                id,
                () -> {
                    owner(id, sub.caller(), "runs:read");
                    device(sub);
                    long high =
                            db.queryForObject(
                                    "SELECT server_seq FROM agent_session WHERE session_id=?",
                                    Long.class,
                                    id);
                    if (after > high) throw new IllegalArgumentException("invalid channel cursor");
                    return sub;
                });
    }

    public DurableStore.Accepted submit(
            String bearer,
            String id,
            String channel,
            String device,
            long epoch,
            DurableStore.Command command) {
        identifiers(channel, device);
        if (command == null
                || command.type() == null
                || !Set.of("text.submit", "audio.end", "interrupt", "run.retry")
                        .contains(command.type()))
            throw new IllegalArgumentException("invalid channel command");
        var caller = security.accountIdentity(bearer);
        owner(id, caller, command.type().equals("interrupt") ? "runs:cancel" : "runs:execute");
        return store.acceptChannel(
                id,
                channel,
                device,
                epoch,
                new DurableStore.Command(
                        command.id(),
                        command.seq(),
                        command.type(),
                        command.text() == null ? "" : command.text(),
                        command.target() == null ? "" : command.target(),
                        command.audio(),
                        command.traceParent()),
                caller);
    }

    /**
     * A page is read only on downstream demand. No per-subscriber event queue or global Session
     * ACK.
     */
    public Map<String, Object> read(Subscription sub, long after, int limit) {
        if (limit < 1 || limit > 64) throw new IllegalArgumentException("invalid event page");
        Map<String, Object> page =
                store.sessionTransaction(
                        sub.session(),
                        () -> {
                            owner(sub.session(), sub.caller(), "runs:read");
                            var own = device(sub);
                            var session =
                                    db.queryForMap(
                                            "SELECT server_seq,event_floor FROM agent_session WHERE"
                                                    + " session_id=?",
                                            sub.session());
                            long high = ((Number) session.get("server_seq")).longValue(),
                                    floor = ((Number) session.get("event_floor")).longValue(),
                                    cursor = after;
                            var frames = new ArrayList<Map<String, Object>>();
                            if (after > high)
                                throw new IllegalArgumentException("invalid event cursor");
                            if (after < floor) {
                                var snapshot = store.snapshot(sub.session());
                                frames.add(Map.of("type", "recovery.gap", "state", snapshot));
                                cursor = high;
                            } else
                                for (ServerEvent raw : store.events(sub.session(), after, limit)) {
                                    var event = raw;
                                    var value = new LinkedHashMap<>(EventJson.fields(event));

                                    if (!event.getGenerationId().isEmpty()) {
                                        var source =
                                                db.queryForList(
                                                        "SELECT i.channel_id,i.device_id FROM"
                                                            + " agent_conversation_channel_input i"
                                                            + " JOIN agent_run r ON"
                                                            + " r.command_id=i.command_id WHERE"
                                                            + " r.run_id=?",
                                                        event.getGenerationId());
                                        if (!source.isEmpty()) {
                                            value.put(
                                                    "source_channel",
                                                    source.getFirst().get("channel_id"));
                                            value.put(
                                                    "source_device",
                                                    source.getFirst().get("device_id"));
                                        }
                                        if (event.getType().equals("audio.chunk")) {
                                            boolean origin =
                                                    !source.isEmpty()
                                                            && sub.channel()
                                                                    .equals(
                                                                            source.getFirst()
                                                                                    .get(
                                                                                            "channel_id"))
                                                            && sub.device()
                                                                    .equals(
                                                                            source.getFirst()
                                                                                    .get(
                                                                                            "device_id"));
                                            if (origin) value.put("__audio_event", event);
                                            else value.put("type", "audio.skipped");
                                        }
                                        if (event.getOutputSeq() > 0)
                                            db.update(
                                                    "INSERT INTO"
                                                        + " agent_conversation_playback(session_id,channel_id,device_id,run_id,delivered_seq)"
                                                        + " VALUES(?,?,?,?,?) ON DUPLICATE KEY"
                                                        + " UPDATE"
                                                        + " delivered_seq=GREATEST(delivered_seq,VALUES(delivered_seq))",
                                                    sub.session(),
                                                    sub.channel(),
                                                    sub.device(),
                                                    event.getGenerationId(),
                                                    event.getOutputSeq());
                                    }
                                    frames.add(value);
                                    cursor = event.getServerSeq();
                                }
                            long at = store.now();
                            if (cursor > ((Number) own.get("delivered_seq")).longValue()
                                    || ((Number) own.get("lease_until")).longValue() < at + 30000)
                                db.update(
                                        "UPDATE agent_conversation_device SET"
                                            + " delivered_seq=GREATEST(delivered_seq,?),lease_until=?,updated_at=?"
                                            + " WHERE session_id=? AND channel_id=? AND device_id=?"
                                            + " AND connection_epoch=?",
                                        cursor,
                                        at + 60000,
                                        at,
                                        sub.session(),
                                        sub.channel(),
                                        sub.device(),
                                        sub.epoch());
                            return Map.of(
                                    "events", frames, "cursor", cursor, "has_more", cursor < high);
                        });
        // Blob reads may use remote storage and must never hold a Session/SQL lock.
        for (var rawFrame : (List<?>) page.get("events")) {
            @SuppressWarnings("unchecked")
            var frame = (Map<String, Object>) rawFrame;
            if (frame.remove("__audio_event") instanceof ServerEvent raw) {
                var event = audio.hydrate(raw);
                frame.put(
                        "audio_base64",
                        Base64.getEncoder().encodeToString(event.getAudio().toByteArray()));
                frame.put("segment_seq", event.getSegmentSeq());
                frame.put("chunk_seq", event.getChunkSeq());
                frame.put("pts_ms", event.getPtsMs());
            }
        }
        store.sessionTransaction(
                sub.session(),
                () -> {
                    owner(sub.session(), sub.caller(), "runs:read");
                    device(sub);
                    return null;
                });
        return page;
    }

    public void acknowledge(
            String bearer,
            String id,
            String channel,
            String device,
            long epoch,
            long seq,
            String run,
            long output,
            boolean discarded) {
        var sub = subscribe(bearer, id, channel, device, epoch, Math.max(0, seq));
        store.sessionTransaction(
                id,
                () -> {
                    owner(id, sub.caller(), "runs:read");
                    var own = device(sub);
                    if (seq < 0 || seq > ((Number) own.get("delivered_seq")).longValue())
                        throw new IllegalArgumentException("invalid device acknowledgement");
                    db.update(
                            "UPDATE agent_conversation_device SET"
                                    + " last_ack_seq=GREATEST(last_ack_seq,?),updated_at=? WHERE"
                                    + " session_id=? AND channel_id=? AND device_id=?",
                            seq,
                            store.now(),
                            id,
                            channel,
                            device);
                    if (run != null && !run.isEmpty()) {
                        var rows =
                                db.queryForList(
                                        "SELECT delivered_seq FROM agent_conversation_playback"
                                            + " WHERE session_id=? AND channel_id=? AND device_id=?"
                                            + " AND run_id=? FOR UPDATE",
                                        id,
                                        channel,
                                        device,
                                        run);
                        if (rows.isEmpty()
                                && discarded
                                && output == 0
                                && db.queryForObject(
                                                "SELECT COUNT(*) FROM agent_run WHERE run_id=? AND"
                                                        + " session_id=?",
                                                Integer.class,
                                                run,
                                                id)
                                        == 1) {
                            db.update(
                                    "INSERT INTO"
                                        + " agent_conversation_playback(session_id,channel_id,device_id,run_id,discarded)"
                                        + " VALUES(?,?,?,?,TRUE)",
                                    id,
                                    channel,
                                    device,
                                    run);
                            return null;
                        }
                        if (rows.isEmpty()
                                || output < 0
                                || output
                                        > ((Number) rows.getFirst().get("delivered_seq"))
                                                .longValue())
                            throw new IllegalArgumentException(
                                    "invalid device playback acknowledgement");
                        db.update(
                                "UPDATE agent_conversation_playback SET"
                                    + " played_seq=GREATEST(played_seq,?),discarded=CASE WHEN"
                                    + " discarded=TRUE OR ?=TRUE THEN TRUE ELSE FALSE END WHERE"
                                    + " session_id=? AND channel_id=? AND device_id=? AND run_id=?",
                                output,
                                discarded,
                                id,
                                channel,
                                device,
                                run);
                    }
                    return null;
                });
    }

    public static final class ChannelCapacity extends RuntimeException {}
}
