package org.streamagent.infrastructure.observability;

import java.sql.SQLException;
import java.util.*;

/** Structural failure metadata only. Never reads exception messages or renders a Throwable. */
public final class FailureDiagnostics {
    private static final int MAX_THROWABLES = 32, MAX_FRAMES = 64;

    private record Node(Throwable failure, int depth) {}

    private FailureDiagnostics() {}

    public static Map<String, String> describe(Throwable failure) {
        if (failure == null) return Map.of();
        try {
            return inspect(failure);
        } catch (RuntimeException | LinkageError ignored) {
            return Map.of(
                    "error.exception_class",
                    className(failure),
                    "error.diagnostics_unavailable",
                    "true");
        }
    }

    private static Map<String, String> inspect(Throwable failure) {
        var values = new LinkedHashMap<String, String>();
        values.put("error.exception_class", className(failure));
        var visited = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        var pending = new ArrayDeque<Node>();
        pending.add(new Node(failure, 0));
        String root = className(failure), source = "", sqlState = "", vendorCode = "";
        int rootDepth = -1, sourceDepth = -1, sqlDepth = -1;
        while (!pending.isEmpty() && visited.size() < MAX_THROWABLES) {
            var node = pending.removeFirst();
            var current = node.failure();
            if (!visited.add(current)) continue;
            if (current instanceof org.streamagent.domain.model.ModelProtocolViolation protocol)
                values.put("error.protocol_reason", protocol.reason());
            if (current instanceof org.streamagent.domain.model.ModelFailure model) {
                values.put("error.model_code", model.code());
                if (model.httpStatus() > 0)
                    values.put("error.http_status", Integer.toString(model.httpStatus()));
            } else if (current instanceof org.streamagent.domain.model.ModelStreamTimeout timeout) {
                values.put("error.model_code", timeout.kind().name());
            }
            if (node.depth() > rootDepth) {
                root = className(current);
                rootDepth = node.depth();
            }
            if (node.depth() > sourceDepth) {
                String candidate = source(current);
                if (!candidate.isEmpty()) {
                    source = candidate;
                    sourceDepth = node.depth();
                }
            }
            var cause = current.getCause();
            if (cause != null && !visited.contains(cause))
                pending.addLast(new Node(cause, node.depth() + 1));
            if (current instanceof SQLException sql) {
                if (node.depth() >= sqlDepth) {
                    String state = sql.getSQLState();
                    sqlState = state != null && state.matches("[A-Z0-9]{5}") ? state : "";
                    vendorCode = Integer.toString(sql.getErrorCode());
                    sqlDepth = node.depth();
                }
                var next = sql.getNextException();
                if (next != null && !visited.contains(next))
                    pending.addLast(new Node(next, node.depth() + 1));
            }
        }
        values.put("error.root_class", root);
        if (!sqlState.isEmpty()) values.put("error.sql_state", sqlState);
        if (!vendorCode.isEmpty()) values.put("error.sql_vendor_code", vendorCode);
        if (!source.isEmpty()) values.put("error.source", source);
        if (!pending.isEmpty()) values.put("error.diagnostics_truncated", "true");
        return Collections.unmodifiableMap(values);
    }

    private static String className(Throwable failure) {
        String name = failure.getClass().getName();
        return name.length() <= 240 && name.matches("[A-Za-z0-9_.$]+") ? name : "unknown";
    }

    private static String source(Throwable failure) {
        var frames = failure.getStackTrace();
        for (int i = 0; i < Math.min(frames.length, MAX_FRAMES); i++) {
            var frame = frames[i];
            String name = frame.getClassName(), method = frame.getMethodName();
            if (name.length() > 240
                    || !(name.startsWith("org.streamagent.") || name.startsWith("db.migration."))
                    || !name.matches("[A-Za-z0-9_.$]+")) continue;
            if (method.length() > 120
                    || !method.matches("[A-Za-z_$][A-Za-z0-9_$]*|<init>|<clinit>")) continue;
            try {
                // StackTraceElement filenames and symbols can be supplied by exception producers.
                // Verify the symbol belongs to loaded application code; never include the filename.
                var type = Class.forName(name, false, FailureDiagnostics.class.getClassLoader());
                var expected = FailureDiagnostics.class.getProtectionDomain().getCodeSource();
                var actual = type.getProtectionDomain().getCodeSource();
                if (expected == null
                        || actual == null
                        || !expected.getLocation().equals(actual.getLocation())) continue;
                boolean declared =
                        method.equals("<init>")
                                || method.equals("<clinit>")
                                || Arrays.stream(type.getDeclaredMethods())
                                        .anyMatch(m -> m.getName().equals(method));
                if (!declared) continue;
                int line = frame.getLineNumber();
                return name + "#" + method + (line > 0 && line <= 100000 ? ":" + line : "");
            } catch (ClassNotFoundException | LinkageError | SecurityException ignored) {
            }
        }
        return "";
    }
}
