package org.streamagent.worker.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.streamagent.domain.execution.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Host-only end-to-end acceptance probe consuming real CLI numeric capture, never provider text. */
public final class PiStatusCaptureProbe {
    public static void main(String[] args) throws Exception {
        var json = new ObjectMapper();
        Path root = Path.of(args[1]);
        if (!Files.exists(root)) Files.createDirectory(root,
                java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                        java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
        int cases = 0;
        for (String line : Files.readAllLines(Path.of(args[0]))) {
            var input = json.readTree(line);
            String scenario = input.path("scenario").asText();
            if (!Set.of("reject400", "stream_failure", "connection_failure").contains(scenario))
                throw new AssertionError("unexpected scenario");
            String run = UUID.randomUUID().toString(), execution = UUID.randomUUID().toString();
            var context = new ExecutionContext(run, "fixture", 7, "", new ExecutionCancellation(),
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(10), () -> {});
            var diagnostics = new PiProtocolDiagnostics(context, 1048576, Set.of());
            for (var status : input.path("statuses")) {
                var record = json.createObjectNode().put("type", "streamagent_transport_status")
                        .put("peer", "model_bridge").put("status", status.intValue());
                // Diagnostic event has no effect on business protocol state.
                if (!new PiRpcProtocol().accept(record).isEmpty()) throw new AssertionError();
                diagnostics.record(record);
            }
            diagnostics.persist(root, null, execution, "PROTOCOL", "engine_stream");
            var saved = json.readTree(root.resolve(execution + "-terminal.json").toFile());
            if (!saved.path("runId").asText().equals(run) || saved.path("epoch").asInt() != 7
                    || !saved.path("executionId").asText().equals(execution)
                    || !saved.path("upstreamHttpStatus").asText().equals("unknown")) throw new AssertionError();
            if (scenario.equals("connection_failure")) {
                if (!saved.path("bridgeHttpStatus").isNull()) throw new AssertionError();
            } else if (saved.path("bridgeHttpStatus").asInt() != (scenario.equals("reject400") ? 400 : 200))
                throw new AssertionError();
            cases++;
        }
        if (cases != 3) throw new AssertionError("three CLI scenarios required");
        System.out.println("real_cli_to_rpc_to_identity_persistence_cases=3 passed=true");
    }
}
