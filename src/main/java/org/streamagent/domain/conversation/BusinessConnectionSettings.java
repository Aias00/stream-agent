package org.streamagent.domain.conversation;

import com.fasterxml.jackson.databind.*;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.ApiAccess;

import java.net.URI;
import java.util.*;

/** Separate from legacy read-only ManagedConnections: no widening of those grants. */
@Component
@ConfigurationProperties(prefix = "agent.conversations.business")
public class BusinessConnectionSettings {
    public record Operation(
            String version, boolean writes, String inputSchema, String outputSchema) {
        public Operation {
            if (version == null
                    || !version.matches("[A-Za-z0-9_.-]{1,32}")
                    || inputSchema == null
                    || outputSchema == null
                    || inputSchema.length() > 16000
                    || outputSchema.length() > 16000)
                throw new IllegalArgumentException("invalid business operation");
            new org.streamagent.domain.tools.ArgumentsValidator(parse(inputSchema));
            new org.streamagent.domain.tools.ResultValidator(parse(outputSchema));
        }

        private static JsonNode parse(String value) {
            try {
                return new ObjectMapper().readTree(value);
            } catch (Exception invalid) {
                throw new IllegalArgumentException("invalid business schema");
            }
        }

        public JsonNode input() {
            return parse(inputSchema);
        }

        public JsonNode output() {
            return parse(outputSchema);
        }
    }

    public static class Connection {
        private String endpoint = "", credentialVariable = "";
        private boolean enabled;
        private Set<String> clients = Set.of(), resources = Set.of();
        private Map<String, Operation> operations = Map.of();

        public String getEndpoint() {
            return endpoint;
        }

        public void setEndpoint(String v) {
            endpoint = v;
        }

        public String getCredentialVariable() {
            return credentialVariable;
        }

        public void setCredentialVariable(String v) {
            credentialVariable = v;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean v) {
            enabled = v;
        }

        public Set<String> getClients() {
            return clients;
        }

        public void setClients(Set<String> v) {
            clients = v;
        }

        public Set<String> getResources() {
            return resources;
        }

        public void setResources(Set<String> v) {
            resources = v;
        }

        public Map<String, Operation> getOperations() {
            return operations;
        }

        public void setOperations(Map<String, Operation> v) {
            operations = v;
        }
    }

    private Map<String, Connection> connections = new LinkedHashMap<>();

    public Map<String, Connection> getConnections() {
        return connections;
    }

    public void setConnections(Map<String, Connection> v) {
        connections = v;
    }

    @jakarta.annotation.PostConstruct
    public void validate() {
        if (connections == null || connections.size() > 64)
            throw new IllegalArgumentException("invalid business connections");
        connections.forEach(
                (id, c) -> {
                    Conversations.identifier(id, 64);
                    var u = URI.create(c.endpoint);
                    boolean loopback =
                            Set.of("localhost", "127.0.0.1", "[::1]")
                                    .contains(Objects.toString(u.getHost(), ""));
                    if (u.getPort() == 0
                            || u.getPort() > 65535
                            || u.getHost() == null
                            || !("https".equals(u.getScheme())
                                    || "http".equals(u.getScheme()) && loopback)
                            || u.getUserInfo() != null
                            || u.getQuery() != null
                            || u.getFragment() != null
                            || !(u.getPath().isEmpty() || u.getPath().equals("/"))
                            || !c.credentialVariable.matches("[A-Z][A-Z0-9_]{0,79}")
                            || c.clients == null
                            || c.clients.isEmpty()
                            || c.clients.size() > 64
                            || c.resources == null
                            || c.resources.size() > 64
                            || c.operations == null
                            || c.operations.isEmpty()
                            || c.operations.size() > 32)
                        throw new IllegalArgumentException("invalid business connection");
                    c.clients.forEach(
                            v -> {
                                if (!v.matches("[A-Za-z0-9_-]{1,64}"))
                                    throw new IllegalArgumentException("invalid business client");
                            });
                    c.resources.forEach(
                            v -> {
                                if (!v.matches("[A-Za-z0-9][A-Za-z0-9_.:/-]{0,127}"))
                                    throw new IllegalArgumentException("invalid resource");
                            });
                    c.operations.forEach(
                            (name, op) -> {
                                Conversations.identifier(name, 64);
                                Objects.requireNonNull(op);
                            });
                });
    }

    public Connection require(String id, String client) {
        var c = connections.get(id);
        if (c == null || !c.enabled || client != null && !c.clients.contains(client))
            throw new org.streamagent.domain.access.ApiProblem(403, "BUSINESS_CONNECTION_DENIED");
        return c;
    }

    public String authority(String id) {
        var c = require(id, null);
        try {
            return ApiAccess.hash(
                    new ObjectMapper()
                            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
                            .writeValueAsString(
                                    List.of(
                                            c.endpoint,
                                            c.credentialVariable,
                                            new TreeSet<>(c.clients),
                                            new TreeSet<>(c.resources),
                                            new TreeMap<>(c.operations))));
        } catch (Exception failure) {
            throw new IllegalStateException("business contract encoding failed", failure);
        }
    }
}
