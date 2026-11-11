package org.streamagent.domain.security;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.*;

/** The supported User profile; unsupported attributes cannot become application grants. */
public final class ScimProtocol {
    private ScimProtocol() {}

    public static final String USER = "urn:ietf:params:scim:schemas:core:2.0:User",
            PATCH = "urn:ietf:params:scim:api:messages:2.0:PatchOp",
            LIST = "urn:ietf:params:scim:api:messages:2.0:ListResponse",
            ERROR = "urn:ietf:params:scim:api:messages:2.0:Error";
    public static final String OIDC =
            "urn:stream-agent:params:scim:schemas:extension:oidc:2.0:User";

    public static final class Invalid extends RuntimeException {
        public final int status;
        public final String type;

        public Invalid(int status, String type) {
            super("SCIM request rejected");
            this.status = status;
            this.type = type;
        }
    }

    private static final ObjectMapper JSON =
            new ObjectMapper()
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .enable(
                            com.fasterxml.jackson.core.JsonParser.Feature
                                    .STRICT_DUPLICATE_DETECTION);

    public static JsonNode parse(byte[] bytes) {
        try {
            var value = JSON.readTree(bytes);
            if (value == null || !value.isObject()) throw new Invalid(400, "invalidSyntax");
            return value;
        } catch (java.io.IOException failure) {
            throw new Invalid(400, "invalidSyntax");
        }
    }

    private static ObjectNode fields(JsonNode source) {
        if (source == null || !source.isObject()) throw new Invalid(400, "invalidValue");
        var out = JSON.createObjectNode();
        source.fields()
                .forEachRemaining(
                        e -> {
                            String key = e.getKey().toLowerCase(Locale.ROOT);
                            if (out.has(key)) throw new Invalid(400, "invalidSyntax");
                            out.set(key, e.getValue());
                        });
        return out;
    }

    private static String text(JsonNode value) {
        if (value == null || !value.isTextual()) throw new Invalid(400, "invalidValue");
        return value.textValue();
    }

    private static void schemas(JsonNode value, String required, Set<String> allowed) {
        if (value == null || !value.isArray() || value.isEmpty() || value.size() > 4)
            throw new Invalid(400, "invalidValue");
        var found = new HashSet<String>();
        for (var schema : value)
            if (!schema.isTextual()
                    || !allowed.contains(schema.textValue())
                    || !found.add(schema.textValue())) throw new Invalid(400, "invalidValue");
        if (!found.contains(required)) throw new Invalid(400, "invalidValue");
    }

    public static ScimUsers.Draft draft(JsonNode value, ScimUsers.User old) {
        var body = fields(value);
        schemas(body.get("schemas"), USER, Set.of(USER, OIDC));
        boolean extensionDeclared = false;
        for (var schema : body.get("schemas"))
            if (schema.textValue().equals(OIDC)) extensionDeclared = true;
        if (!extensionDeclared || !body.has(OIDC.toLowerCase(Locale.ROOT)))
            throw new Invalid(400, "invalidValue");
        body.fieldNames()
                .forEachRemaining(
                        name -> {
                            if (!Set.of(
                                            "schemas",
                                            "id",
                                            "meta",
                                            "username",
                                            "displayname",
                                            "externalid",
                                            "active",
                                            OIDC.toLowerCase(Locale.ROOT))
                                    .contains(name)) throw new Invalid(400, "invalidValue");
                        });
        String name = text(body.get("username")),
                display = body.hasNonNull("displayname") ? text(body.get("displayname")) : name;
        String external = body.hasNonNull("externalid") ? text(body.get("externalid")) : null;
        if (body.has("active") && !body.get("active").isBoolean())
            throw new Invalid(400, "invalidValue");
        boolean active = !body.has("active") || body.get("active").booleanValue();
        String subject = old == null ? null : old.subject();
        if (body.has(OIDC.toLowerCase(Locale.ROOT))) {
            var extension = fields(body.get(OIDC.toLowerCase(Locale.ROOT)));
            if (extension.size() != 1 || !extension.has("subject"))
                throw new Invalid(400, "invalidValue");
            subject = text(extension.get("subject"));
        }
        try {
            return new ScimUsers.Draft(name, display, external, active, subject);
        } catch (IllegalArgumentException failure) {
            throw new Invalid(400, "invalidValue");
        }
    }

    public static ScimUsers.Draft patch(JsonNode value, ScimUsers.User old) {
        var body = fields(value);
        schemas(body.get("schemas"), PATCH, Set.of(PATCH));
        if (body.size() != 2
                || !body.has("operations")
                || !body.get("operations").isArray()
                || body.get("operations").isEmpty()
                || body.get("operations").size() > 32) throw new Invalid(400, "invalidSyntax");
        var current = (ObjectNode) JSON.valueToTree(resource(old, ""));
        for (var raw : body.get("operations")) {
            var operation = fields(raw);
            String op = text(operation.get("op")).toLowerCase(Locale.ROOT);
            if (!Set.of("add", "replace", "remove").contains(op))
                throw new Invalid(400, "invalidSyntax");
            operation
                    .fieldNames()
                    .forEachRemaining(
                            k -> {
                                if (!Set.of("op", "path", "value").contains(k))
                                    throw new Invalid(400, "invalidSyntax");
                            });
            if (!operation.has("path")) {
                if (op.equals("remove")) throw new Invalid(400, "noTarget");
                var values = fields(operation.get("value"));
                if (values.isEmpty()) throw new Invalid(400, "invalidValue");
                values.fields()
                        .forEachRemaining(e -> change(current, e.getKey(), e.getValue(), false));
            } else {
                String path = text(operation.get("path")).toLowerCase(Locale.ROOT);
                if (!op.equals("remove") && !operation.has("value"))
                    throw new Invalid(400, "invalidValue");
                change(current, path, operation.get("value"), op.equals("remove"));
            }
        }
        return draft(current, old);
    }

    private static void change(ObjectNode current, String path, JsonNode value, boolean remove) {
        String key =
                switch (path) {
                    case "username" -> "userName";
                    case "displayname" -> "displayName";
                    case "externalid" -> "externalId";
                    case "active" -> "active";
                    default -> null;
                };
        if (key != null) {
            if (remove) {
                if (key.equals("userName")) throw new Invalid(400, "mutability");
                if (!current.has(key)) throw new Invalid(400, "noTarget");
                current.remove(key);
            } else current.set(key, value);
            return;
        }
        if (path.equals(OIDC.toLowerCase(Locale.ROOT))
                || path.equals(OIDC.toLowerCase(Locale.ROOT) + ":subject")) {
            if (remove) throw new Invalid(400, "mutability");
            String proposed;
            if (path.endsWith(":subject")) proposed = text(value);
            else {
                var extension = fields(value);
                if (extension.size() != 1 || !extension.has("subject"))
                    throw new Invalid(400, "invalidValue");
                proposed = text(extension.get("subject"));
            }
            if (!current.path(OIDC).path("subject").asText().equals(proposed))
                throw new Invalid(400, "mutability");
            return;
        }
        if (Set.of("id", "meta", "schemas").contains(path)) throw new Invalid(400, "mutability");
        throw new Invalid(400, "invalidPath");
    }

    public static String etag(long revision) {
        return "W/\"" + revision + "\"";
    }

    public static long version(List<String> headers) {
        if (headers == null || headers.isEmpty()) return 0;
        if (headers.size() == 1 && headers.getFirst().equals("*")) return 0;
        if (headers.size() != 1 || !headers.getFirst().matches("W/\"[1-9][0-9]{0,18}\""))
            throw new Invalid(400, "invalidValue");
        try {
            return Long.parseLong(headers.getFirst().substring(3, headers.getFirst().length() - 1));
        } catch (NumberFormatException failure) {
            throw new Invalid(400, "invalidValue");
        }
    }

    public static Map<String, Object> resource(ScimUsers.User user, String base) {
        var result = new LinkedHashMap<String, Object>();
        result.put("schemas", List.of(USER, OIDC));
        result.put("id", user.id());
        result.put("userName", user.userName());
        result.put("displayName", user.displayName());
        result.put("active", user.active());
        if (user.externalId() != null) result.put("externalId", user.externalId());
        result.put(OIDC, Map.of("subject", user.subject()));
        result.put(
                "meta",
                Map.of(
                        "resourceType",
                        "User",
                        "created",
                        Instant.ofEpochMilli(user.createdAt()).toString(),
                        "lastModified",
                        Instant.ofEpochMilli(user.updatedAt()).toString(),
                        "version",
                        etag(user.revision()),
                        "location",
                        base + "/Users/" + user.id()));
        return result;
    }

    public record Filter(String sql, List<Object> values) {
        public Filter {
            values = List.copyOf(values);
        }

        @Override
        public String toString() {
            return "ScimFilter[redacted]";
        }
    }

    public static Filter filter(String expression) {
        return ScimFilter.parse(expression, JSON);
    }
}
