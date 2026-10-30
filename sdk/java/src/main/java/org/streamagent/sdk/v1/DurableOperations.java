package org.streamagent.sdk.v1;

import java.util.Map;
import java.util.Objects;

/** Recovery and persistence boundary; it never invents a new operation/idempotency key. */
public final class DurableOperations {
  public enum Action { SUBMIT_SAME_KEY, RESUME_TASK, READ_RESULT, RETURN_RESULT, REJECT_TERMINAL, REJECT_VALIDATION, REJECT_STATE }
  public record Recovery(Action action, OperationStore.Operation operation) {}
  private final OperationStore store;
  private final JsonCodec codec;
  public DurableOperations(OperationStore store, JsonCodec codec) {
    this.store = Objects.requireNonNull(store); this.codec = Objects.requireNonNull(codec);
  }
  public Recovery resume(String operationId) {
    var row = read(operationId);
    return new Recovery(decide(row), row);
  }
  public static Action decide(OperationStore.Operation row) {
    if (row == null || row.idempotencyKey() == null || row.idempotencyKey().isBlank()) return Action.REJECT_STATE;
    if (row.binding() == null || row.identity() == null || row.committedSequence() < 0
        || (row.taskId() != null && !V1Protocol.validTaskId(row.taskId()))) return Action.REJECT_STATE;
    if (!java.util.Set.of("PENDING", "VALIDATED", "FAILED", "INVALID").contains(row.resultValidation())) return Action.REJECT_STATE;
    if ("FAILED".equals(row.resultValidation()) || "INVALID".equals(row.resultValidation())) return Action.REJECT_VALIDATION;
    if (V1Protocol.failure(row.status())) return Action.REJECT_TERMINAL;
    if (row.resultJson() != null) {
      if (row.taskId() == null || !"COMPLETED".equals(row.status()) || !"VALIDATED".equals(row.resultValidation())) return Action.REJECT_STATE;
      return Action.RETURN_RESULT;
    }
    if (row.taskId() == null) {
      if (!java.util.Set.of("NEW", "SUBMITTING", "UNKNOWN").contains(row.status())) return Action.REJECT_STATE;
      return Action.SUBMIT_SAME_KEY;
    }
    if ("COMPLETED".equals(row.status())) return Action.READ_RESULT;
    if ("QUEUED".equals(row.status()) || "RUNNING".equals(row.status())) return Action.RESUME_TASK;
    return Action.REJECT_STATE;
  }
  public OperationStore.Operation accepted(String operationId, Map<String, Object> task) {
    var row = read(operationId);
    if (java.util.Set.of(Action.REJECT_VALIDATION, Action.REJECT_TERMINAL, Action.REJECT_STATE).contains(decide(row))) {
      throw new ProtocolException("TERMINAL_OPERATION");
    }
    var receipt = V1Protocol.task(task, row.taskId(), row.binding());
    var committed = store.accepted(operationId, receipt);
    same(row, committed);
    if (decide(committed) == Action.REJECT_STATE || !receipt.taskId().equals(committed.taskId())) throw new ProtocolException("STORE_CONTRACT");
    return committed;
  }
  public V1Protocol.ResultReceipt validateResult(String operationId, Map<String, Object> result) {
    var row = read(operationId);
    try { return V1Protocol.result(result, row.taskId(), row.binding()); }
    catch (ProtocolException e) {
      store.rejected(operationId, "RESULT_CONTRACT_MISMATCH");
      throw e;
    }
  }
  public <T> T complete(String operationId, Map<String, Object> result, Class<T> resultType) {
    var original = read(operationId);
    var bound = validateResult(operationId, result);
    String canonical;
    T data;
    try {
      canonical = codec.write(bound.data());
      data = codec.read(canonical, resultType);
      if (data == null) throw new IllegalArgumentException();
    } catch (Exception e) {
      store.rejected(operationId, "RESULT_TYPE_MISMATCH");
      throw new ProtocolException("RESULT_TYPE_MISMATCH");
    }
    var committed = store.completed(operationId, canonical);
    same(original, committed);
    if (!Objects.equals(original.taskId(), committed.taskId())
        || !"COMPLETED".equals(committed.status()) || !canonical.equals(committed.resultJson()) || !"VALIDATED".equals(committed.resultValidation())) {
      throw new ProtocolException("STORE_CONTRACT");
    }
    return data;
  }
  private OperationStore.Operation read(String id) {
    var row = store.read(id);
    if (row == null || !Objects.equals(id, row.operationId())) throw new ProtocolException("STORE_CONTRACT");
    return row;
  }
  private static void same(OperationStore.Operation before, OperationStore.Operation after) {
    if (after == null || !Objects.equals(before.operationId(), after.operationId())
        || !Objects.equals(before.idempotencyKey(), after.idempotencyKey())
        || !Objects.equals(before.binding(), after.binding()) || !Objects.equals(before.identity(), after.identity())
        || !Objects.equals(before.requestHash(), after.requestHash())
        || !Objects.equals(before.identityHash(), after.identityHash())
        || after.committedSequence() < before.committedSequence()) throw new ProtocolException("STORE_CONTRACT");
  }
}
