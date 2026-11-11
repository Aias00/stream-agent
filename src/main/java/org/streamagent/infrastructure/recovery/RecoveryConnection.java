package org.streamagent.infrastructure.recovery;

import static org.streamagent.infrastructure.recovery.RecoveryFiles.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;

/** Secrets are read from an owner-only file, never from command arguments or diagnostic output. */
final class RecoveryConnection {
    final Properties values;
    final String database;
    private final int ioTimeoutMs;

    RecoveryConnection(Path path) throws IOException {
        this(path, 1800000);
    }

    RecoveryConnection(Path path, int ioTimeoutMs) throws IOException {
        if (ioTimeoutMs < 100) throw new Failure("invalid_database_timeout");
        this.ioTimeoutMs = ioTimeoutMs;
        privatePath(path, false);
        if (Files.size(path) > 16384) throw new Failure("connection_file_too_large");
        values = new Properties();
        try (var input = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            values.load(input);
        }
        Set<String> known =
                Set.of(
                        "host",
                        "port",
                        "database",
                        "user",
                        "password",
                        "sslMode",
                        "sslCa",
                        "trustCertificateKeyStoreUrl",
                        "trustCertificateKeyStorePassword");
        if (!known.containsAll(values.stringPropertyNames()))
            throw new Failure("unknown_connection_property");
        database = name(required("database"));
        String host = required("host");
        if (!host.matches("[A-Za-z0-9.:-]{1,253}")
                || !required("port").matches("[0-9]{1,5}")
                || Integer.parseInt(required("port")) < 1
                || Integer.parseInt(required("port")) > 65535)
            throw new Failure("invalid_database_address");
        required("user");
        required("password");
        String mode = values.getProperty("sslMode", "VERIFY_IDENTITY");
        if (!mode.equals("VERIFY_IDENTITY")
                && !(mode.equals("DISABLED")
                        && Set.of("127.0.0.1", "localhost", "::1").contains(host)))
            throw new Failure("verified_tls_required");
        values.setProperty("sslMode", mode);
        for (String key : values.stringPropertyNames())
            if (values.getProperty(key).chars().anyMatch(c -> c < 32 || c == 127))
                throw new Failure("invalid_connection_property");
        if (values.containsKey("trustCertificateKeyStoreUrl")
                && !values.getProperty("trustCertificateKeyStoreUrl").startsWith("file:"))
            throw new Failure("local_trust_store_required");
    }

    static String name(String name) throws Failure {
        if (name == null || !name.matches("[A-Za-z][A-Za-z0-9_]{0,63}"))
            throw new Failure("invalid_database_identifier");
        return name;
    }

    String required(String key) throws Failure {
        String value = values.getProperty(key);
        if (value == null || value.isEmpty()) throw new Failure("missing_connection_property");
        return value;
    }

    Connection open(String selected) throws Exception {
        if (selected != null) name(selected);
        Class.forName("com.mysql.cj.jdbc.Driver");
        String host = required("host");
        if (host.contains(":")) host = "[" + host + "]";
        var properties = new Properties();
        for (String key :
                List.of(
                        "user",
                        "password",
                        "sslMode",
                        "trustCertificateKeyStoreUrl",
                        "trustCertificateKeyStorePassword"))
            if (values.containsKey(key)) properties.setProperty(key, values.getProperty(key));
        properties.setProperty("useCursorFetch", "true");
        properties.setProperty("useServerPrepStmts", "true");
        properties.setProperty("connectTimeout", String.valueOf(Math.min(10000, ioTimeoutMs)));
        properties.setProperty("socketTimeout", String.valueOf(ioTimeoutMs));
        properties.setProperty("allowMultiQueries", "false");
        var connection =
                DriverManager.getConnection(
                        "jdbc:mysql://"
                                + host
                                + ":"
                                + required("port")
                                + "/"
                                + (selected == null ? "" : selected),
                        properties);
        try (var sql = connection.createStatement()) {
            sql.execute("SET time_zone='+00:00'");
            sql.execute("SET SESSION lock_wait_timeout=30");
        }
        return connection;
    }

    Path clientFile(Path workspace) throws IOException {
        var file = file(workspace.resolve("mysql.cnf"));
        var body = new StringBuilder("[client]\nprotocol=TCP\ndefault-character-set=utf8mb4\n");
        for (String key : List.of("host", "port", "user", "password", "sslMode", "sslCa"))
            if (values.containsKey(key)) {
                String option =
                        switch (key) {
                            case "sslMode" -> "ssl-mode";
                            case "sslCa" -> "ssl-ca";
                            default -> key;
                        };
                body.append(option)
                        .append("=\"")
                        .append(values.getProperty(key).replace("\\", "\\\\").replace("\"", "\\\""))
                        .append("\"\n");
            }
        Files.writeString(file, body.toString(), StandardCharsets.UTF_8);
        return file;
    }
}
