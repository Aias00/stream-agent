# @stream-agent/client 0.1.0

Server-only TypeScript/JavaScript client for Stream Agent v1/v2, Node.js 22+. The package ships compiled ESM JavaScript and declarations, has no runtime dependencies, and must never be bundled into a browser with an API key.

```ts
import { StreamAgentClient, DurableOperations, type OperationStore } from '@stream-agent/client';
const client = new StreamAgentClient({ origin: 'https://agent.example.test', apiKey });
const operations = new DurableOperations(client);
await operations.ensureTask(store, signal);
await operations.observe(store, { signal });
```

`OperationStore` is implemented by the business application. `load()` returns the frozen origin, explicit identity (`{tenant, subject}` or explicit `null` for legacy application scope), capability/version, trusted schema hash, original request, input fingerprint, original idempotency key, known task ID, and committed cursor. API keys are credentials, not part of the operation identity: same-application rotation keeps the operation intact. Unknown submission outcomes replay identical bytes with the same key. Known and terminal tasks are never recreated.

`commitTask()` must commit the receipt before resolving. `commitEvents()` must atomically persist business changes and the event cursor, check owner authorization, and fence worker ownership/lease; only its resolved committed record advances the resume cursor. The SDK validates task and result envelopes and deduplicates sequence numbers. Application result DTO/schema and business invariants still require validation in the transaction; previews remain unvalidated. A rejected commit leaves the prior cursor available for replay.

`observe()` handles bounded UTF-8 SSE decoding, backpressure while the adapter commits, finite frame/stream/count limits, idle/total timeouts, and 410 recovery using the same task/result. An abort or close stops observation only. `cancelTask()` is the separate explicit remote cancellation operation. Errors carry stable codes without response text, credential, URL, or underlying cause. HTTP uses exact v1 paths, rejects redirects, and permits HTTP only when explicitly enabled for loopback tests.

Defaults: JSON response 128 KiB, request 1 MiB, per-request timeout 15 s, total request deadline 60 s, at most 3 attempts; SSE frame 128 KiB, stream 8 MiB / 8192 frames, idle 45 s / total 180 s, 16-frame batches. Interrupted observations can resume from the business store's committed cursor. Limits are configurable with finite hard ceilings.

Build/test: `npm ci --ignore-scripts && npm test`. Tests run the shared `../conformance/v1.json` corpus and additional transport/store regressions. Build and tests do not require an Agent service.

Local distribution (no registry publish):

```sh
node scripts/sync-vendor.mjs /absolute/business-project/vendor/stream-agent
# In the business repository, pin the generated file: dependency and commit its lockfile.
npm install --ignore-scripts -w @food/api ./vendor/stream-agent/stream-agent-client-0.1.0.tgz
```

The explicit sync command creates an npm tarball and `manifest.json` containing package version, artifact SHA-256, and a digest of SDK source files. It never edits a business package or assumes a sibling repository. Rebuild and sync explicitly when upgrading; runtime imports must resolve from the installed tarball rather than a workspace symlink.

## 应用持久会话（独立可选协议）

新增会话 HTTP/SSE 入口，保留原 Task 零历史协议和路径允许列表。TypeScript 提供 create/get/submit/cancel/close 及 openConversationEvents，Java AgentHttp 提供 conversationRequest/conversationEvents；均要求明确业务租户和用户。首版没有专用双向音频状态机，WS 命令及媒体格式见[应用会话指南](../../docs/application-conversations.md)。不要用 Task 的结果/事件验证器解释 Conversation 数据。

会话增强接口（流式输入记录、业务操作、用户 Memory、预约/投递 ACK）由 `conversationRequest` 提供受限路径传输；不扩大旧 Task 请求入口。详见仓库 `docs/conversation-extensions.md`。音频 WebSocket 状态机与供应商桥接需要接入方实现。

已识别完成的输入可 POST `/api/v1/conversations/{id}/inputs/{input}/submit`，携带原 audio.end 的 Idempotency-Key，不重新发送音频。TS 提供 `submitConversationInput`。完成事件中的 `output_text_included=false` 表示从同源 `result_ref` 获取完整回答；按实际正文大小配置有界 HTTP 响应预算，不把元数据事件当截断的回答。

Read-only execution evidence: `await client.getExecution(binding, identity)`. The response binds task and capability identifiers and reports durable server timing, execution epochs, bounded step/call details and all-recorded-call usage. Null client TTFT or business delivery fields mean unmeasured, not zero. This query does not resume tasks or refresh provider usage.

公共容量：`await client.capacity(identity)` 校验 `/api/v1/capacity` 快照；它不是执行预留。HTTP 错误上的 `reason`、`retryable`、`retryAfterMs` 是脱敏反馈，长等待由宿主调度。SDK 尊重服务端 `retryable=false`，不会对存储限额等所有 429 一概自动重试；短暂重试仍受原最大尝试数与总超时限制，并使用原幂等请求。

### Rules-first automatic routing (opt-in)

`previewRoute(request, identity)` evaluates rules without creating a Task.
`dispatchRoute(request, identity, idempotencyKey)` returns a durable routing receipt;
`routeDecision(id, identity)` retrieves it with the same business identity. Text-only
requests may omit input; other structured fields must satisfy the selected capability Schema.

```ts
const receipt = await client.dispatchRoute(
  { task_type: 'pr_review', input: { text: preparedReviewInput } },
  { tenant: 'team', subject: 'alice' }, stableOperationId,
);
if (receipt.task_id) {
  // Continue through the standard v3 task API, SSE and result endpoints.
  console.log(receipt.task_id);
} else {
  // NO_MATCH / AMBIGUOUS / NEEDS_INPUT / UNAVAILABLE / SHADOW_ONLY.
  console.log(receipt.decision.outcome, receipt.decision.missingFields);
}
```

Keep the same key after an uncertain response. Use a new key after changing input.
Routing has its own transport allowlist; `requestJson` retains its original v1 boundary.
See [routing contract](../../docs/task-routing.md); rules do not grant capabilities or tool permissions.


## Phase4 platform clients

All five facades are exported from the package root. They share the client's
credentials, identity headers, response budgets and bounded error handling.

```ts
import {StreamAgentClient, ContextResources, V2Tasks, WorkItems,
  TaskDeliveryTools, ApplicationConversations, validateResult} from '@stream-agent/client';
const identity = {tenant: 'workspace', subject: 'user'};
const http = new StreamAgentClient({origin: 'https://agent.example',
  apiKey: process.env.AGENT_KEY!, maxResponseBytes: 1048576});
const resources = new ContextResources(http, identity);
const uploaded = await resources.upload({name: 'notes.md', media_type: 'text/markdown', text: '# Notes'}, storedUploadKey);
const tasks = new V2Tasks(http, identity);
const accepted = await tasks.submit(frozenV2Request, storedTaskKey);
const snapshot = await tasks.get(accepted.id as string); // recovery_decisions preserved
const envelope = await tasks.result(accepted.id as string);
const result = validateResult(envelope, frozenBinding); // then validate/commit business data
const work = new WorkItems(http, identity);
const page = await work.list(null, 50); // feed page.next_cursor into the next call
const deliveries = new TaskDeliveryTools(http, identity, 2); // choose 1 for v1 tasks
const conversations = new ApplicationConversations(http, identity);
const conversation = await conversations.create({capability_id: 'chat', capability_version: '1'}, storedConversationKey);
await conversations.turn(conversation.id as string, {text: 'Hello'}, storedTurnKey);
```

The stored keys, frozen requests and binding above come from the host's durable
operation store. `tasks.events(id, committedCursor, signal, false, 'worker_1')`
returns a Response; consume its bytes with `SseDecoder` and commit each frame/cursor
before reading more. `conversations.events(id, committedCursor, signal)` has no
preview/consumer query. The facades also expose the remaining methods in the
[route and persistence contract](../platform.md), including deliveries/ack and
input submission. `npm test` consumes the shared v2 fixture as well as the
unchanged v1 suite. Neither facade selection nor an HTTP failure changes the
chosen API protocol.
