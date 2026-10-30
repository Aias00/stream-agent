package org.streamagent.sdk.v1;

/**
 * Durable host adapter. Every mutation must commit before returning; no network inside its transaction.
 * The host authorizes the owner and freezes identity/version/request hash before exposing an operation.
 * Methods must reject conflicting receipts and result replacement, including concurrent callbacks.
 */
public interface OperationStore {
  Operation read(String operationId);
  Operation accepted(String operationId, V1Protocol.TaskReceipt receipt);
  Operation completed(String operationId, String canonicalResultJson);
  void rejected(String operationId, String validationCode);

  record Operation(String operationId, String idempotencyKey, V1Protocol.Binding binding,
      V1Protocol.Identity identity, String taskId, String status, String resultValidation,
      String resultJson, long committedSequence, String requestHash, String identityHash) {}
}
