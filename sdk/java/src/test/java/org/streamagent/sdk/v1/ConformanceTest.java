package org.streamagent.sdk.v1;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.core.type.TypeReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/** All shared protocol/recovery/SSE cases execute SDK code. Transport cases use actual loopback HTTP separately. */
class ConformanceTest {
  static final TestJson JSON = new TestJson();
  static Map<String, Object> suite() throws Exception {
    return JSON.readObject(Files.readAllBytes(Path.of(System.getProperty("conformance.file"))));
  }
  @SuppressWarnings("unchecked") static Map<String, Object> map(Object value) { return (Map<String, Object>) value; }
  @SuppressWarnings("unchecked") static List<Map<String, Object>> cases(Map<String, Object> suite) { return (List<Map<String, Object>>) suite.get("cases"); }
  static V1Protocol.Binding binding(Map<String, Object> suite) {
    var b = map(suite.get("binding"));
    return new V1Protocol.Binding((String)b.get("capability_id"), (String)b.get("capability_version"), (String)b.get("schema_hash"));
  }
  static OperationStore.Operation operation(Map<String, Object> input, V1Protocol.Binding binding) {
    return new OperationStore.Operation("operation", (String)input.get("idempotency_key"), binding,
        new V1Protocol.Identity("synthetic-space", "synthetic-user"), (String)input.get("task_id"),
        (String)input.get("status"), (String)input.get("result_validation"),
        Boolean.TRUE.equals(input.get("has_result")) ? "{\"answer\":\"合成结果\"}" : null,
        0, "a".repeat(64), "b".repeat(64));
  }
  @TestFactory Stream<DynamicTest> protocolRecoveryAndSseCases() throws Exception {
    var suite = suite();
    return cases(suite).stream().filter(c -> !"transport".equals(c.get("kind")))
        .map(c -> DynamicTest.dynamicTest((String)c.get("id"), () -> execute(c, binding(suite))));
  }
  private void execute(Map<String, Object> fixture, V1Protocol.Binding binding) {
    var input = map(fixture.get("input")); var expect = map(fixture.get("expect"));
    switch ((String) fixture.get("kind")) {
      case "task_receipt", "result_receipt" -> {
        var failure = assertDoesNotThrow(() -> {
          try {
            if ("task_receipt".equals(fixture.get("kind"))) {
              V1Protocol.task(map(input.get("body")), (String)input.get("expected_task_id"), binding);
            } else V1Protocol.result(map(input.get("body")), (String)input.get("expected_task_id"), binding);
            return null;
          } catch (ProtocolException e) { return e; }
        });
        assertEquals(expect.get("accepted"), failure == null);
        if (failure != null) assertEquals(expect.get("error"), failure.code());
      }
      case "recovery" -> {
        var row = operation(input, binding);
        var store = new MemoryStore(row);
        var result = new DurableOperations(store, JSON).resume(row.operationId());
        assertEquals(expect.get("action"), result.action().name());
        assertEquals(input.get("idempotency_key"), result.operation().idempotencyKey());
        assertEquals(1, store.reads);
        assertEquals(expect.get("post_count"), result.action() == DurableOperations.Action.SUBMIT_SAME_KEY ? 1 : 0);
      }
      case "sse" -> sse(input, expect);
      default -> fail("Unimplemented conformance kind: " + fixture.get("kind"));
    }
  }
  @SuppressWarnings("unchecked") private void sse(Map<String,Object> input, Map<String,Object> expect) {
    var frames = new ArrayList<Map<String,Object>>();
    var cursor = new AtomicReference<>((String)input.get("initial_cursor"));
    var delivered = new AtomicInteger();
    String taskId = (String)input.get("expected_task_id");
    var commits = (List<Boolean>)input.getOrDefault("commit_outcomes", List.of());
    ProtocolException failure = null;
    try {
      if (cursor.get() != null) V1Protocol.sequence(taskId, cursor.get());
      var parser = new SseBody.Parser(frame -> {
        var value = new java.util.LinkedHashMap<String,Object>();
        value.put("event", frame.event()); value.put("id", frame.id()); value.put("data", frame.data());
        frames.add(value);
        if (Boolean.TRUE.equals(input.get("delivery"))) {
          long seq = V1Protocol.sequence(taskId, frame.id());
          if (cursor.get() != null && seq <= V1Protocol.sequence(taskId, cursor.get())) return false;
          int index = delivered.getAndIncrement();
          if (index < commits.size() && !commits.get(index)) throw new ProtocolException("COMMIT_FAILED");
          cursor.set(frame.id());
        }
        return input.get("cancel_after_frames") instanceof Number count && delivered.get() >= count.intValue();
      }, new SseBody.Limits(((Number)input.get("max_frame_bytes")).intValue(), 8L * 1024 * 1024, 8192));
      boolean stopped = false;
      for (String chunk : (List<String>)input.get("chunks_hex")) {
        for (byte value : HexFormat.of().parseHex(chunk)) {
          if (parser.accept(value)) { stopped = true; break; }
        }
        if (stopped) break;
      }
      if (!stopped) parser.finish();
    } catch (ProtocolException e) { failure = e; }
    assertEquals(expect.get("accepted"), failure == null);
    if (failure != null) assertEquals(expect.get("error"), failure.code());
    assertEquals(expect.get("frames"), frames);
    if (expect.containsKey("committed_cursor")) assertEquals(expect.get("committed_cursor"), cursor.get());
    if (expect.containsKey("delivered_count")) assertEquals(expect.get("delivered_count"), delivered.get());
  }

  static class MemoryStore implements OperationStore {
    Operation row; int reads; int writes; String rejection;
    MemoryStore(Operation row) { this.row = row; }
    @Override public Operation read(String id) { reads++; return row; }
    @Override public Operation accepted(String id, V1Protocol.TaskReceipt receipt) {
      writes++; row = copy(receipt.taskId(), receipt.status().name(), row.resultValidation(), row.resultJson()); return row;
    }
    @Override public Operation completed(String id, String data) {
      if (!"COMPLETED".equals(row.status())) throw new ProtocolException("STORE_CONTRACT");
      writes++; row = copy(row.taskId(), row.status(), "VALIDATED", data); return row;
    }
    @Override public void rejected(String id, String code) { rejection = code; }
    Operation copy(String task, String status, String validation, String result) {
      return new Operation(row.operationId(), row.idempotencyKey(), row.binding(), row.identity(), task,
          status, validation, result, row.committedSequence(), row.requestHash(), row.identityHash());
    }
  }
}
