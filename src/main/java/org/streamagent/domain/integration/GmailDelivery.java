package org.streamagent.domain.integration;

import static org.streamagent.domain.integration.GoogleGmail.*;

import com.fasterxml.jackson.databind.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.security.UserLogins;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/** Explicit user confirmation over a frozen intent; never exposed as an Agent tool. */
@Component
public final class GmailDelivery {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final GoogleGmail gmail;

    public GmailDelivery(JdbcTemplate db, ObjectMapper json, GoogleGmail gmail) {
        this.db = db;
        this.json = json;
        this.gmail = gmail;
    }

    public record Preview(
            String operationId,
            String confirmationToken,
            String from,
            List<String> to,
            List<String> cc,
            String subject,
            String body,
            long expiresAt,
            String status) {
        @Override
        public String toString() {
            return "MailPreview[redacted]";
        }
    }

    private void id(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{16,64}"))
            throw new Failure(400, "invalid_gmail_operation");
    }

    private static List<String> addresses(List<String> values, boolean required) {
        if (values == null) values = List.of();
        if (values.size() > 20 || required && values.isEmpty())
            throw new Failure(400, "invalid_gmail_recipients");
        var result = new LinkedHashSet<String>();
        for (String v : values) {
            if (v == null
                    || v.length() > 254
                    || !v.matches(
                            "[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+(?:\\.[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+)*@[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?)+"))
                throw new Failure(400, "invalid_gmail_recipients");
            result.add(v);
        }
        return List.copyOf(result);
    }

    private List<Map<String, Object>> rows(UserLogins.LoginSession s, String id) {
        return db.queryForList(
                "SELECT * FROM agent_google_mail_delivery WHERE tenant_id=? AND user_id=? AND"
                        + " operation_id=?",
                s.tenant(),
                s.user(),
                id);
    }

    private JsonNode payload(UserLogins.LoginSession s, Map<String, Object> row) {
        try {
            return json.readTree(
                    gmail.crypt(row.get("payload_cipher").toString(), owner(s), false));
        } catch (Exception e) {
            throw new Failure(503, "gmail_credentials_unavailable");
        }
    }

    private Preview preview(UserLogins.LoginSession s, Map<String, Object> row) {
        var p = payload(s, row);
        return new Preview(
                row.get("operation_id").toString(),
                p.path("confirmationToken").asText(),
                p.path("from").asText(),
                json.convertValue(
                        p.get("to"),
                        new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {}),
                json.convertValue(
                        p.get("cc"),
                        new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {}),
                p.path("subject").asText(),
                p.path("body").asText(),
                ((Number) row.get("expires_at")).longValue(),
                row.get("status").toString());
    }

    private HttpResponse<java.io.InputStream> call(HttpRequest request) {
        try {
            return gmail.transport().send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (Exception e) {
            throw new Failure(502, "gmail_upstream_unavailable");
        }
    }

    private JsonNode read(HttpResponse<java.io.InputStream> response) {
        try (var in = response.body()) {
            byte[] bytes = in.readNBytes(131073);
            if (bytes.length > 131072) throw new Failure(502, "gmail_invalid_response");
            return json.readTree(bytes);
        } catch (Exception e) {
            throw new Failure(502, "gmail_invalid_response");
        }
    }

    private String account(String access) {
        var r =
                call(
                        HttpRequest.newBuilder(
                                        URI.create(
                                                "https://gmail.googleapis.com/gmail/v1/users/me/profile?fields=emailAddress"))
                                .timeout(Duration.ofSeconds(30))
                                .header("Authorization", "Bearer " + access)
                                .GET()
                                .build());
        var value = read(r);
        if (r.statusCode() != 200) throw new Failure(502, "gmail_profile_unavailable");
        return addresses(List.of(value.path("emailAddress").asText()), true).getFirst();
    }

    public record Sender(String email, boolean primary, boolean defaultSender) {}

    public record Senders(List<Sender> items, boolean requiresAuthorization) {}

    private Senders senders(String access, String primary) {
        var response =
                call(
                        HttpRequest.newBuilder(
                                        URI.create(
                                                "https://gmail.googleapis.com/gmail/v1/users/me/settings/sendAs?fields=sendAs(sendAsEmail,isPrimary,isDefault,verificationStatus)"))
                                .timeout(Duration.ofSeconds(30))
                                .header("Authorization", "Bearer " + access)
                                .GET()
                                .build());
        var data = read(response);
        if (response.statusCode() == 403) {
            boolean missing = false;
            for (var error : data.path("error").path("errors"))
                missing |= "insufficientPermissions".equals(error.path("reason").asText());
            for (var detail : data.path("error").path("details"))
                missing |= "ACCESS_TOKEN_SCOPE_INSUFFICIENT".equals(detail.path("reason").asText());
            if (missing) return new Senders(List.of(new Sender(primary, true, true)), true);
            throw new Failure(502, "gmail_senders_unavailable");
        }
        if (response.statusCode() != 200
                || !data.path("sendAs").isArray()
                || data.path("sendAs").size() > 100)
            throw new Failure(502, "gmail_senders_unavailable");
        var entries = new LinkedHashMap<String, Sender>();
        entries.put(primary.toLowerCase(Locale.ROOT), new Sender(primary, true, false));
        for (var value : data.path("sendAs")) {
            String email = value.path("sendAsEmail").asText();
            boolean main = email.equalsIgnoreCase(primary);
            if (!main && !value.path("verificationStatus").asText().equals("accepted")) continue;
            email = addresses(List.of(email), true).getFirst();
            entries.put(
                    email.toLowerCase(Locale.ROOT),
                    new Sender(email, main, value.path("isDefault").asBoolean(false)));
        }
        return new Senders(List.copyOf(entries.values()), false);
    }

    public Senders senders(UserLogins.LoginSession s) {
        String c = gmail.connection(s), a = gmail.access(s, c);
        return senders(a, account(a));
    }

    private String select(String access, String primary, String requested) {
        if (requested == null || requested.isBlank() || requested.equalsIgnoreCase(primary))
            return primary;
        var choices = senders(access, primary);
        if (choices.requiresAuthorization())
            throw new Failure(403, "gmail_alias_permission_required");
        return choices.items().stream()
                .filter(v -> v.email().equalsIgnoreCase(requested))
                .map(Sender::email)
                .findFirst()
                .orElseThrow(() -> new Failure(403, "gmail_sender_not_verified"));
    }

    public Map<String, Object> preferences(UserLogins.LoginSession s) {
        var found =
                db.queryForList(
                        "SELECT * FROM agent_google_mail_preference WHERE tenant_id=? AND"
                                + " user_id=?",
                        s.tenant(),
                        s.user());
        if (found.isEmpty()) return Map.of("revision", 0L, "defaultSender", "", "stale", false);
        var row = found.getFirst();
        boolean stale;
        try {
            stale = !hash(gmail.connection(s)).equals(row.get("connection_hash"));
        } catch (Failure e) {
            if (!e.code.equals("gmail_not_connected")) throw e;
            stale = true;
        }
        return Map.of(
                "revision",
                ((Number) row.get("revision")).longValue(),
                "defaultSender",
                stale ? "" : row.get("sender_email"),
                "stale",
                stale);
    }

    public Map<String, Object> savePreferences(
            UserLogins.LoginSession s, String sender, long expected) {
        if (expected < 0 || expected >= 9007199254740991L || sender == null)
            throw new Failure(400, "invalid_gmail_preference");
        String choice = sender.isBlank() ? "" : addresses(List.of(sender), true).getFirst();
        String connection = gmail.connection(s);
        if (!choice.isEmpty()) {
            String access = gmail.access(s, connection);
            choice = select(access, account(access), choice);
        }
        if (!hash(gmail.connection(s)).equals(hash(connection)))
            throw new Failure(409, "gmail_account_changed");
        long now = System.currentTimeMillis();
        if (expected == 0) {
            try {
                db.update(
                        "INSERT INTO agent_google_mail_preference VALUES(?,?,?,?,1,?)",
                        s.tenant(),
                        s.user(),
                        choice,
                        hash(connection),
                        now);
            } catch (org.springframework.dao.DuplicateKeyException e) {
                throw new Failure(409, "gmail_preference_conflict");
            }
        } else if (db.update(
                        "UPDATE agent_google_mail_preference SET"
                            + " sender_email=?,connection_hash=?,revision=revision+1,updated_at=?"
                            + " WHERE tenant_id=? AND user_id=? AND revision=?",
                        choice,
                        hash(connection),
                        now,
                        s.tenant(),
                        s.user(),
                        expected)
                != 1) throw new Failure(409, "gmail_preference_conflict");
        return preferences(s);
    }

    /**
     * Private account ledger metadata; never decrypts mail content or exposes confirmation tokens.
     */
    public Map<String, Object> history(UserLogins.LoginSession s, int limit) {
        if (limit < 1 || limit > 50) throw new Failure(400, "invalid_gmail_history");
        var items =
                db.query(
                        "SELECT operation_id,status,message_id,thread_id,created_at,expires_at FROM"
                            + " agent_google_mail_delivery WHERE tenant_id=? AND user_id=? AND"
                            + " created_at<? ORDER BY created_at DESC,operation_id DESC LIMIT ?",
                        (r, n) -> {
                            var value = new LinkedHashMap<String, Object>();
                            value.put("operationId", r.getString(1));
                            String state = r.getString(2);
                            if (state.equals("PREPARED")
                                    && r.getLong(6) < System.currentTimeMillis()) state = "EXPIRED";
                            value.put("status", state.equals("STARTED") ? "UNKNOWN" : state);
                            value.put("messageId", r.getString(3));
                            value.put("threadId", r.getString(4));
                            value.put("createdAt", r.getLong(5));
                            return value;
                        },
                        s.tenant(),
                        s.user(),
                        Long.MAX_VALUE,
                        limit);
        return Map.of("items", items);
    }

    public Preview prepare(
            UserLogins.LoginSession s,
            String operation,
            List<String> to,
            List<String> cc,
            String subject,
            String body) {
        return prepare(s, operation, to, cc, subject, body, null);
    }

    public Preview prepare(
            UserLogins.LoginSession s,
            String operation,
            List<String> to,
            List<String> cc,
            String subject,
            String body,
            String requestedFrom) {
        String choice =
                requestedFrom == null || requestedFrom.isBlank()
                        ? ""
                        : addresses(List.of(requestedFrom), true)
                                .getFirst()
                                .toLowerCase(Locale.ROOT);
        id(operation);
        to = addresses(to, true);
        cc = addresses(cc, false);
        if (to.size() + cc.size() > 20
                || subject == null
                || subject.isBlank()
                || subject.length() > 998
                || subject.codePoints().anyMatch(c -> c < 32 || c == 127)
                || body == null
                || body.isBlank()
                || body.length() > 250000) throw new Failure(400, "invalid_gmail_message");
        String fingerprint;
        try {
            fingerprint =
                    hash(
                            json.writeValueAsString(
                                    choice.isEmpty()
                                            ? List.of(to, cc, subject, body)
                                            : List.of(to, cc, subject, body, choice)));
        } catch (Exception e) {
            throw new Failure(400, "invalid_gmail_message");
        }
        var old = rows(s, operation);
        if (!old.isEmpty()) {
            if (!fingerprint.equals(old.getFirst().get("request_hash")))
                throw new Failure(409, "gmail_operation_conflict");
            if ("SENT".equals(old.getFirst().get("status")))
                return new Preview(
                        operation,
                        "",
                        "",
                        to,
                        cc,
                        subject,
                        body,
                        ((Number) old.getFirst().get("expires_at")).longValue(),
                        "SENT");
            return preview(s, old.getFirst());
        }
        if (db.queryForObject(
                        "SELECT COUNT(*) FROM agent_google_mail_delivery WHERE tenant_id=? AND"
                                + " user_id=?",
                        Integer.class,
                        s.tenant(),
                        s.user())
                >= 4096) throw new Failure(429, "gmail_delivery_storage_limited");
        String connection = gmail.connection(s),
                access = gmail.access(s, connection),
                primary = account(access),
                from = select(access, primary, choice),
                confirmation = random();
        long now = System.currentTimeMillis();
        String encrypted;
        try {
            encrypted =
                    gmail.crypt(
                            json.writeValueAsString(
                                    Map.of(
                                            "from",
                                            from,
                                            "account",
                                            primary,
                                            "to",
                                            to,
                                            "cc",
                                            cc,
                                            "subject",
                                            subject,
                                            "body",
                                            body,
                                            "confirmationToken",
                                            confirmation)),
                            owner(s),
                            true);
        } catch (Exception e) {
            throw new Failure(503, "gmail_credentials_unavailable");
        }
        try {
            db.update(
                    "INSERT INTO"
                        + " agent_google_mail_delivery(tenant_id,user_id,operation_id,request_hash,confirmation_hash,connection_hash,payload_cipher,status,created_at,expires_at)"
                        + " VALUES(?,?,?,?,?,?,?,'PREPARED',?,?)",
                    s.tenant(),
                    s.user(),
                    operation,
                    fingerprint,
                    hash(confirmation),
                    hash(connection),
                    encrypted,
                    now,
                    now + 900000);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            return prepare(s, operation, to, cc, subject, body, requestedFrom);
        }
        return preview(s, rows(s, operation).getFirst());
    }

    public Map<String, String> sendConfirmed(
            UserLogins.LoginSession s, String operation, String confirmation) {
        id(operation);
        var found = rows(s, operation);
        if (found.isEmpty()) throw new Failure(404, "gmail_delivery_not_found");
        var row = found.getFirst();
        if (confirmation == null
                || confirmation.length() > 128
                || !java.security.MessageDigest.isEqual(
                        hash(confirmation).getBytes(StandardCharsets.US_ASCII),
                        row.get("confirmation_hash")
                                .toString()
                                .getBytes(StandardCharsets.US_ASCII)))
            throw new Failure(403, "gmail_confirmation_required");
        if ("SENT".equals(row.get("status"))) return receipt(row);
        if (!"PREPARED".equals(row.get("status")))
            throw new Failure(409, "gmail_send_outcome_unknown");
        if (((Number) row.get("expires_at")).longValue() < System.currentTimeMillis())
            throw new Failure(409, "gmail_confirmation_expired");
        String connection = gmail.connection(s);
        if (!hash(connection).equals(row.get("connection_hash")))
            throw new Failure(409, "gmail_account_changed");
        String access = gmail.access(s, connection);
        var p = payload(s, row);
        String primary = account(access);
        if (!primary.equalsIgnoreCase(
                p.has("account") ? p.path("account").asText() : p.path("from").asText()))
            throw new Failure(409, "gmail_account_changed");
        String from = select(access, primary, p.path("from").asText());
        if (!from.equalsIgnoreCase(p.path("from").asText())
                || !hash(gmail.connection(s)).equals(row.get("connection_hash")))
            throw new Failure(409, "gmail_account_changed");
        if (db.update(
                        "UPDATE agent_google_mail_delivery SET status='STARTED' WHERE tenant_id=?"
                                + " AND user_id=? AND operation_id=? AND status='PREPARED' AND"
                                + " expires_at>=?",
                        s.tenant(),
                        s.user(),
                        operation,
                        System.currentTimeMillis())
                != 1) throw new Failure(409, "gmail_send_outcome_unknown");
        try {
            String mime =
                    "From: "
                            + from
                            + "\r\nTo: "
                            + String.join(", ", json.convertValue(p.get("to"), String[].class))
                            + "\r\n"
                            + (p.get("cc").isEmpty()
                                    ? ""
                                    : "Cc: "
                                            + String.join(
                                                    ", ",
                                                    json.convertValue(p.get("cc"), String[].class))
                                            + "\r\n")
                            + "Subject: "
                            + encodedSubject(p.path("subject").asText())
                            + "\r\nMessage-ID: <"
                            + hash(owner(s) + "\n" + operation)
                            + "@stream-agent.local>\r\n"
                            + "MIME-Version: 1.0\r\n"
                            + "Content-Type: text/plain; charset=UTF-8\r\n"
                            + "Content-Transfer-Encoding: base64\r\n\r\n"
                            + Base64.getMimeEncoder(76, "\r\n".getBytes(StandardCharsets.US_ASCII))
                                    .encodeToString(
                                            p.path("body")
                                                    .asText()
                                                    .getBytes(StandardCharsets.UTF_8));
            String raw =
                    Base64.getUrlEncoder()
                            .withoutPadding()
                            .encodeToString(mime.getBytes(StandardCharsets.UTF_8));
            var response =
                    call(
                            HttpRequest.newBuilder(
                                            URI.create(
                                                    "https://gmail.googleapis.com/gmail/v1/users/me/messages/send"))
                                    .timeout(Duration.ofSeconds(30))
                                    .header("Authorization", "Bearer " + access)
                                    .header("Content-Type", "application/json")
                                    .POST(
                                            HttpRequest.BodyPublishers.ofString(
                                                    json.writeValueAsString(Map.of("raw", raw))))
                                    .build());
            var value = read(response);
            if (response.statusCode() != 200) throw new Failure(502, "gmail_send_outcome_unknown");
            String message = value.path("id").asText(), thread = value.path("threadId").asText();
            if (!message.matches("[A-Za-z0-9_-]{1,128}") || !thread.matches("[A-Za-z0-9_-]{1,128}"))
                throw new Failure(502, "gmail_send_outcome_unknown");
            db.update(
                    "UPDATE agent_google_mail_delivery SET"
                            + " status='SENT',message_id=?,thread_id=?,payload_cipher='' WHERE"
                            + " tenant_id=? AND user_id=? AND operation_id=? AND status='STARTED'",
                    message,
                    thread,
                    s.tenant(),
                    s.user(),
                    operation);
            return Map.of("status", "SENT", "messageId", message, "threadId", thread);
        } catch (Exception e) {
            throw new Failure(502, "gmail_send_outcome_unknown");
        }
    }

    private Map<String, String> receipt(Map<String, Object> row) {
        return Map.of(
                "status",
                "SENT",
                "messageId",
                row.get("message_id").toString(),
                "threadId",
                row.get("thread_id").toString());
    }
}
