package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.file.*;
import java.util.*;

/**
 * Deployment-owned destinations and secret references. No API request can add an endpoint or
 * secret.
 */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public class ConnectionCatalog {
    public record Connector(
            String id, String endpoint, Map<String, String> credentials, Set<String> operations) {
        public Connector {
            ManagedConnections.reference(id);
            Objects.requireNonNull(endpoint);
            URI uri;
            try {
                uri = URI.create(endpoint);
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("invalid connector destination");
            }
            if (uri.getScheme() == null
                    || !Set.of("http", "https").contains(uri.getScheme())
                    || uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getFragment() != null
                    || uri.getQuery() != null
                    || endpoint.length() > 2048)
                throw new IllegalArgumentException("invalid connector destination");
            if (credentials == null || credentials.isEmpty() || credentials.size() > 32)
                throw new IllegalArgumentException("invalid connector credential references");
            credentials = Map.copyOf(credentials);
            credentials.forEach(
                    (ref, variable) -> {
                        ManagedConnections.reference(ref);
                        if (variable == null || !variable.matches("[A-Z][A-Z0-9_]{0,79}"))
                            throw new IllegalArgumentException(
                                    "invalid credential environment reference");
                    });
            operations = ManagedConnections.operations(operations);
            if (operations.isEmpty())
                throw new IllegalArgumentException("connector requires read-only operations");
        }

        @Override
        public String toString() {
            return "Connector[id=" + id + ",operations=" + operations + "]";
        }
    }

    private record Configuration(List<Connector> connectors) {}

    private final Map<String, Connector> connectors;
    private final Environment environment;

    @org.springframework.beans.factory.annotation.Autowired
    public ConnectionCatalog(ObjectMapper json, Environment environment) {
        this(read(json, environment), environment);
    }

    public ConnectionCatalog(List<Connector> entries, Environment environment) {
        this.environment = Objects.requireNonNull(environment);
        if (entries == null || entries.size() > 64)
            throw new IllegalArgumentException("invalid connection catalog");
        var indexed = new TreeMap<String, Connector>();
        for (var entry : entries)
            if (entry == null || indexed.putIfAbsent(entry.id(), entry) != null)
                throw new IllegalArgumentException("duplicate connector reference");
        connectors = Collections.unmodifiableMap(indexed);
    }

    private static List<Connector> read(ObjectMapper json, Environment environment) {
        String file = environment.getProperty("agent.api.connection-catalog", "");
        if (file.isBlank()) return List.of();
        try {
            Path path = Path.of(file);
            byte[] bytes;
            try (var input = Files.newInputStream(path)) {
                bytes = input.readNBytes(131073);
            }
            if (bytes.length > 131072)
                throw new IllegalArgumentException("connection catalog too large");
            var reader =
                    json.copy()
                            .enable(
                                    com.fasterxml.jackson.databind.DeserializationFeature
                                            .FAIL_ON_UNKNOWN_PROPERTIES,
                                    com.fasterxml.jackson.databind.DeserializationFeature
                                            .FAIL_ON_TRAILING_TOKENS);
            reader.getFactory()
                    .enable(
                            com.fasterxml.jackson.core.JsonParser.Feature
                                    .STRICT_DUPLICATE_DETECTION);
            reader.getFactory()
                    .setStreamReadConstraints(
                            com.fasterxml.jackson.core.StreamReadConstraints.builder()
                                    .maxNestingDepth(16)
                                    .maxStringLength(4096)
                                    .maxNumberLength(32)
                                    .build());
            return reader.readValue(bytes, Configuration.class).connectors();
        } catch (Exception invalid) {
            throw new IllegalArgumentException("invalid deployment connection catalog");
        }
    }

    public List<Map<String, Object>> publicCatalog() {
        return connectors.values().stream()
                .map(
                        c ->
                                Map.<String, Object>of(
                                        "id",
                                        c.id(),
                                        "credentialRefs",
                                        c.credentials().keySet().stream().sorted().toList(),
                                        "operations",
                                        c.operations().stream().sorted().toList()))
                .toList();
    }

    public Connector require(String connectorRef, String credentialRef, Set<String> operations) {
        var connector = connectors.get(connectorRef);
        if (connector == null
                || !connector.credentials().containsKey(credentialRef)
                || operations == null
                || !connector.operations().containsAll(operations))
            throw new ApiProblem(403, "CONNECTION_CATALOG_DENIED");
        return connector;
    }

    /**
     * Includes destination and secret location, never secret contents, so value rotation preserves
     * authority.
     */
    public String authorityHash(String connectorRef, String credentialRef, Set<String> operations) {
        var connector = require(connectorRef, credentialRef, operations);
        return ApiAccess.hash(
                connector.id()
                        + "\n"
                        + connector.endpoint()
                        + "\n"
                        + credentialRef
                        + "\n"
                        + connector.credentials().get(credentialRef)
                        + "\n"
                        + String.join("\n", new TreeSet<>(operations)));
    }

    /**
     * Trusted adapter only. This value must never enter a task, event, model prompt or audit
     * record.
     */
    public String credential(String connectorRef, String credentialRef, Set<String> operations) {
        var connector = require(connectorRef, credentialRef, operations);
        String value = environment.getProperty(connector.credentials().get(credentialRef));
        if (value == null
                || value.isBlank()
                || value.length() > 16384
                || value.indexOf('\r') >= 0
                || value.indexOf('\n') >= 0)
            throw new ApiProblem(503, "CONNECTION_CREDENTIAL_UNAVAILABLE");
        return value;
    }
}
