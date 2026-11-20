# Java SDK 0.1.0

`org.streamagent:stream-agent-java-sdk:0.1.0` targets Java 21 and has no runtime dependencies. It is an independent Maven project; it does not change the platform's module structure. This increment packages artifacts locally and does not publish to a registry.

## Build and package

```sh
env JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home mvn -f sdk/java/pom.xml verify
JAVA_HOME=/path/to/jdk21 python3 sdk/java/package-sdk.py \
  --maven /path/to/mvn --output /tmp/stream-agent-java-sdk-0.1.0
```

Packaging performs a clean build and all tests, verifies that sources did not change during the build, then writes the JAR, POM and `manifest.json`. The manifest binds artifact SHA-256 hashes to a digest of the ordered source-file hash map. Maven's fixed `project.build.outputTimestamp` makes repeated builds with the same toolchain reproducible. Maven plugins and test dependencies use fixed versions; `mvn -o ... verify` works once those build dependencies are cached. Normal SDK consumers need only the JAR.

The shared fixtures are `sdk/conformance/v1.json`. Tests execute every fixture: task/result bindings, recovery, SSE framing and commit failures, plus real loopback HTTP transport. Additional tests check limits, redirects, credentials, adapter identity and sanitized codec failures. No real model or platform credentials are used.

## Minimal host integration

Provide a `JsonCodec` using your chosen JSON library and an `OperationStore` backed by durable transactions:

```java
JsonCodec json = hostStrictJsonCodec; // Reject duplicate keys and trailing JSON; preserve integers.
OperationStore store = hostDatabaseAdapter;
DurableOperations operations = new DurableOperations(store, json);
var recovery = operations.resume(existingOperationId);

switch (recovery.action()) {
  case SUBMIT_SAME_KEY -> {
    // Use the stored key, frozen binding, identity and unchanged request body.
    var acceptedBody = postOriginalTask(recovery.operation());
    operations.accepted(existingOperationId, acceptedBody);
  }
  case RESUME_TASK -> reconnectOriginalTask(recovery.operation());
  case READ_RESULT -> fetchOriginalResult(recovery.operation());
  case RETURN_RESULT -> useStoredResult(recovery.operation().resultJson());
  case REJECT_STATE, REJECT_TERMINAL, REJECT_VALIDATION -> stopWithoutCreatingTask();
}

// Once a formal result and COMPLETED state have been durably received:
Answer answer = operations.complete(existingOperationId, resultEnvelope, Answer.class);
```

These orchestration functions are application callbacks, not SDK methods. The SDK calls `OperationStore.read`, `accepted`, `completed` and `rejected` on the real path; an in-memory adapter does not provide crash recovery. The host must authorize the owner, atomically create/freeze the operation, validate input/material fingerprints, preserve previous version contracts and protect concurrent writes. Mutations commit before returning and cannot change the operation ID, idempotency key, binding, identity or fingerprints. The SDK validates returned receipts and forbids cursor regression.

`V1Protocol` validates task/result identity, capability version, schema hash and `VALIDATED` receipts, as well as material counts, UTF-8 sizes and cursor ownership. It does not run an arbitrary JSON Schema engine. Typed DTO decoding and business consistency checks remain separate from upstream validation. Credentials are transport configuration, never part of operation identity; legitimate key rotation does not recreate a task.

## HTTP and SSE

`AgentHttp` permits HTTPS or explicitly enabled loopback HTTP, rejects redirects and paths outside its fixed v1 routes, and enforces bounded request/response sizes and a total response deadline. Use `new V1Protocol.Identity(tenant, subject)` for scoped callers. `Identity.application()` is an explicit legacy application-only mode; invalid or missing user identity never silently selects it.

`SseBody` decodes strict UTF-8 across arbitrary network fragments, accepts CR/LF/CRLF, supports BOM and multiline `data`, and bounds each frame, the stream and frame count. Its handler runs synchronously before another network delivery is requested. Persist the event and its sequence in one host transaction, then return from the handler; received bytes alone must never advance `Last-Event-ID`. Truncated UTF-8 fails, while an otherwise valid frame without a final blank line is discarded at EOF. Default limits preserve Interview's 128 KiB frame / 8 MiB stream / 8,192 frame budgets.

Cancelling a subscription or closing `AgentHttp` stops local transport only. Remote cancellation requires an explicit POST to the original task's `/cancel` endpoint. Reconnect policy, bounded retries, 410 status/result reconciliation, preview persistence, owner ACL and application result commit remain host responsibilities in this increment. Interview adopts these SDK primitives while retaining its existing JPA journal and event transactions.

## 应用持久会话（独立可选协议）

新增会话 HTTP/SSE 入口，保留原 Task 零历史协议和路径允许列表。TypeScript 提供 create/get/submit/cancel/close 及 openConversationEvents，Java AgentHttp 提供 conversationRequest/conversationEvents；均要求明确业务租户和用户。首版没有专用双向音频状态机，WS 命令及媒体格式见[应用会话指南](../../docs/application-conversations.md)。不要用 Task 的结果/事件验证器解释 Conversation 数据。

会话增强接口（流式输入记录、业务操作、用户 Memory、预约/投递 ACK）由 `conversationRequest` 提供受限路径传输；不扩大旧 Task 请求入口。详见仓库 `docs/conversation-extensions.md`。音频 WebSocket 状态机与供应商桥接需要接入方实现。

已识别完成的输入可 POST `/api/v1/conversations/{id}/inputs/{input}/submit`，携带原 audio.end 的 Idempotency-Key，不重新发送音频。TS 提供 `submitConversationInput`。完成事件中的 `output_text_included=false` 表示从同源 `result_ref` 获取完整回答；按实际正文大小配置有界 HTTP 响应预算，不把元数据事件当截断的回答。

Read-only execution evidence is available through `AgentHttp.request("GET", "/api/v1/tasks/" + taskId + "/execution", null, null, identity, timeout)`. Decode using the host JSON codec. This reports server boundaries and bounded attempt/call details; it does not estimate client TTFT or retry execution. The transport refuses writes to this path.

公共容量：`AgentHttp.capacity(identity, timeout)` 只允许 GET；用宿主 `JsonCodec` 解码后交给 `ExecutionCapacity.parse`。`CapacityFeedback.read(response, codec)` 提取有界、脱敏的错误原因、可重试性和等待建议，不自行重新提交任务。保持原幂等键与正文；容量快照只是建议，不是预留。

### Rules-first routing transport

`AgentHttp.routingRequest(...)` is a separate, bounded v3 route family:
POST `/api/v3/routes/preview` (JSON, no idempotency key),
POST `/api/v3/routes/dispatch` (JSON and stable idempotency key), and
GET `/api/v3/routes/decisions/{uuid}`. It reuses the configured origin, timeout,
response bound, API Key and business identity headers. Ordinary `request` keeps
its existing v1 allowlist. Responses are raw bounded JSON bytes; inspect the
routing outcome before continuing with the returned v3 Task ID. A clarification
receipt contains no task. See [routing contract](../../docs/task-routing.md).


## Phase4 platform clients

Public facades in `org.streamagent.sdk.v1` also cover the fixed v2 platform routes.
The package name remains compatible; it does not force a v1 request protocol.
Every facade accepts the existing AgentHttp, host JsonCodec, immutable Identity,
and a request Duration. Runtime dependencies remain zero.

```java
try (var http = new AgentHttp(URI.create("https://agent.example"), false,
    System.getenv("AGENT_KEY"), Duration.ofSeconds(5), 1048576)) {
  var identity = new V1Protocol.Identity("workspace", "user");
  var resources = new ContextResources(http, json, identity, Duration.ofSeconds(15));
  var uploaded = resources.upload(Map.of("name", "notes.md", "media_type", "text/markdown", "text", "# Notes"), storedUploadKey).join();
  var tasks = new V2Tasks(http, json, identity, Duration.ofSeconds(15));
  var accepted = tasks.submit(frozenV2Request, storedTaskKey).join();
  var snapshot = tasks.get((String) accepted.get("id")).join(); // recovery_decisions retained
  var envelope = tasks.result((String) accepted.get("id")).join();
  var result = V1Protocol.result(envelope, (String) accepted.get("id"), frozenBinding);
  var work = new WorkItems(http, json, identity, Duration.ofSeconds(15));
  var page = work.list(null, 50).join();
  var deliveries = new TaskDeliveryTools(http, json, identity, Duration.ofSeconds(15), 2);
  var conversations = new ApplicationConversations(http, json, identity, Duration.ofSeconds(15));
  var conversation = conversations.create(Map.of("capability_id", "chat", "capability_version", "1"), storedConversationKey).join();
  conversations.turn((String) conversation.get("id"), Map.of("text", "Hello"), storedTurnKey).join();
}
```

`json`, stored keys, frozen request and binding belong to the host application.
Use `tasks.events(id, committedCursor, false, "worker_1", new SseBody(handler))`
with a bounded duration; check the returned HTTP status before treating it as a
successful stream. A synchronous handler must persist its event and cursor before
returning. JSON calls complete exceptionally with `PlatformHttpException` for
HTTP errors (unwrap CompletionException); its `feedback()` exposes sanitized
reason/retry guidance. No call automatically retries or creates a new key.
The [shared contract](../platform.md) documents every method, body/key requirement,
recovery/reconciliation view, content-export limit and verified scope.
The standard Maven test suite consumes both v1.json and v2-platform.json through
real offline loopback HTTP, including SSE and headers/body/query assertions.
