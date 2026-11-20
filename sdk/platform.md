# Platform HTTP clients (Phase 4)

TypeScript, Java 21 and Python expose `ContextResources`, `V2Tasks`, `WorkItems`,
`TaskDeliveryTools`, and `ApplicationConversations`. These are server-side clients;
API keys stay in the host application. Java retains the historical
`org.streamagent.sdk.v1` package name for binary/source compatibility, including
its new v2 facade. Python retains the `stream-agent-admission` distribution name
and all existing capacity/pressure exports.

The protocol authority is the controller source under
`src/main/java/org/streamagent/gateway/api/`. These facades build fixed paths,
retain explicit tenant/subject headers, bound bodies and streams, and never
follow redirects. HTTP is permitted only for explicitly enabled loopback tests.
They return complete JSON object envelopes, including recovery decisions and
optional reconciliation fields, without narrowing or renaming server fields.
Business DTO/schema validation remains the caller's responsibility.

## Route and command contract

In this table `{id}`, `{input}`, `{task}`, `{operation}`, `{turn}` and `{delivery}`
are canonical lowercase UUIDs. `body` is a JSON object, `key` is the original
persisted idempotency key (`[A-Za-z0-9_.:-]{1,128}`). Method names are camelCase in
TypeScript/Java and snake_case in Python. Each facade also has the constructors
shown in its language README.

| Facade/method | HTTP route | Body and key |
| --- | --- | --- |
| ContextResources.upload | POST `/api/v1/context-resources` | `{name,media_type,text}`, key |
| get / content | GET `/{id}` / `/{id}/content` under that root | none |
| release / delete / forget | POST `/{id}/release`, DELETE `/{id}`, DELETE `/{id}/history` | none |
| usage | GET `/api/v1/context-resources/usage` | none |
| V2Tasks.capabilities / capability | GET `/api/v2/capabilities`, GET `/{capability}?version={version}` | none |
| submit | POST `/api/v2/tasks` | frozen task request, key |
| get / execution / usage / result | GET `/api/v2/tasks/{id}` and `/execution`, `/usage`, `/result` | none |
| cancel | POST `/api/v2/tasks/{id}/cancel` | `{expected_revision}`, key |
| events | GET `/api/v2/tasks/{id}/events?preview={boolean}[&consumer={consumer}]` | optional `Last-Event-ID` header |
| WorkItems.create / list | POST / GET `/api/v1/work-items` | create: `{goal,deadline_seconds?}`, key; list: `cursor?`, `limit` query |
| get / input | GET `/{id}` / `/{id}/inputs/{input}` under that root | none |
| append | POST `/{id}/inputs` | `{expected_revision,text}`, key |
| execute | POST `/{id}/inputs/{input}/execute` | `{expected_revision,task}`; **no key** (server derives dispatch identity) |
| recovery | POST `/{id}/recovery` | `{expected_revision,status,error_code,retry_at,attempt_count}`, key |
| retry | POST `/{id}/inputs/{input}/retry` | `{expected_revision}`, key |
| transition | POST `/{id}/transitions` | `{expected_revision,action,reason}`, key |
| TaskDeliveryTools.prepare | POST `/api/v{1\|2}/tasks/{task}/delivery-tools` | `{tool,version,operation,resource,parameters}`, key |
| start / receipt / get | POST `/{operation}/start`, POST `/{operation}/receipt`, GET `/{operation}` under that root | start/get: none; receipt: receipt object, **no key** |
| ApplicationConversations.create / get | POST `/api/v1/conversations`, GET `/{id}` | create: `{capability_id,capability_version}`, key |
| turn / getTurn / cancelTurn | POST `/{id}/turns`, GET `/{id}/turns/{turn}`, POST `/{id}/turns/{turn}/cancel` | turn: `{text}`, key; others: none |
| close / input / submitInput | POST `/{id}/close`, GET `/{id}/inputs/{input}`, POST `/{id}/inputs/{input}/submit` | only submitInput requires key; **no body** |
| deliveries / ack | GET `/{id}/deliveries`, POST `/{id}/deliveries/{delivery}/ack` | none |
| events | GET `/{id}/events` under the conversations root | optional `Last-Event-ID`; **no query parameters** |

Context upload accepts `text/plain` or `text/markdown`, up to 64,000 Unicode
characters / 256 KiB of UTF-8 text; the service bounds the encoded upload JSON to
1 MiB. Resource names are at most 200 UTF-16 code units. The SDK request ceiling
is 1 MiB, so valid multi-byte text is not truncated by an old 64 KiB default.
**The current resource `/content` controller returns the whole bounded body and
accepts no pagination query.** It returns 410 after body purge. Tool-side context
browsing has a separate paginated protocol; these clients do not invent a new
HTTP pagination route. Raise the response budget when exporting larger bodies
(TypeScript's default is 128 KiB; Java/Python examples use 1 MiB).

WorkItem list cursors are the last UUID, passed unchanged with `limit=1..100`
(default 50). The response retains `items` and nullable `next_cursor`. A null
cursor starts the list; an invalid or empty cursor fails before transport.
Conversation turn input is nonblank and at most 4,000 UTF-16 code units.
V2 cancellation revisions are supplied explicitly by the caller from the latest
snapshot; a 409 never triggers a new key or an automatic revision change.

Recovery reads use **existing views**: `V2Tasks.get(id).recovery_decisions`
contains the persisted `original_code`, category, stage, action,
`retry_eligible`, `next_retry_at`, epoch and terminal/attention evidence.
`WorkItems.get(id).recovery` contains business recovery status and retry metadata;
its input view can embed the original task snapshot. There is no separate public
recovery-decision URL. These reads and the `recovery` metadata command do not
execute a retry. The explicit `retry` and `execute` commands retain their separate
server permission, revision and external-effect safety checks.

Delivery responses preserve `status`, `effect`, receipt, and any optional
`reconciliation_status`/`reconciliation` fields verbatim. The inspected controller
currently guarantees operation status/effect/receipt, not a separate
reconciliation read route. The conformance fixture includes optional synthetic
reconciliation fields to prove they survive round trips; their presence is not a
new server guarantee. `effect=UNKNOWN` is unresolved evidence and never permission
to resend an external write. Selecting protocol 1 or 2 is explicit and never
changes after a response failure.

## Persistence, errors and SSE

Persist the original request, key, identity, capability/version and schema hash
before submitting. Recover a known task by reading that task; replay an uncertain
keyed submission only with the same bytes/key. The facades do not allocate keys,
maintain a second durable queue, automatically execute recovery, or auto-ack a
business delivery. Existing v1 durable adapters retain their original behavior;
these new JSON primitives do not silently turn a v2 task into a v1 operation.
The v2 formal result envelope has the same task/version/schema-hash/VALIDATED
binding as v1, so TypeScript `validateResult` and Java `V1Protocol.result` can
validate it against the host's frozen binding. The host must also validate its
business DTO before committing a result. Conversation turns have their own
receipt shape and are not task result envelopes.

JSON HTTP failures are sanitized. TypeScript exposes `StreamAgentError` with
status, reason, retryable and retryAfterMs; Java exposes `PlatformHttpException`
with status and `CapacityFeedback`; Python exposes `StreamAgentError` with code,
status, reason, retryable and retry_after_seconds. Arbitrary upstream text and
credentials are excluded from exception messages. 400/401/403/404/409/410/413 are
returned to the caller. Retry advice is bounded to one hour; nonretryable 429
storage errors are preserved. Java/Python perform one request per call. TypeScript
retains bounded retries for reads and keyed commands; commands without keys are
sent once, including uncertain delivery start/receipt and WorkItem execute.

SSE resumes only from the host's last **committed** `{id}:{sequence}` cursor.
Cross-owner, zero, noncanonical and overflowing cursors fail locally. Consumer
IDs for v2 are `[a-z0-9][a-z0-9_-]{0,63}`. TS returns an authenticated `Response`
for `SseDecoder`; Java accepts a `SseBody`; Python returns a closeable generator of
`SseFrame(event,id,data)`. These decoders bound UTF-8 frames/stream/frame counts,
handle CR/LF/CRLF, discard an incomplete final frame, and reject malformed UTF-8.
Java's event future retains the HTTP status and returns no frames on a non-200;
check that status before treating the stream as successful. TS reports a 410 as
`HISTORY_UNAVAILABLE`; Python reports HTTP_ERROR with status 410. Read the original
task/result after history expiry, without creating another task or manufacturing
a checkpoint. Persist a frame and cursor in one host transaction before requesting
more data. Closing a stream, cancelling its local request, or timing out never
sends a remote cancel or an ACK.

## Offline verification and limits

All three standard test commands consume every case in
[`conformance/v2-platform.json`](conformance/v2-platform.json); v1.json remains
unchanged. TypeScript injects fetch; Java and Python run local synthetic HTTP
servers. Tests assert method, exact path/query, body, credential/identity headers,
key and cursor presence/absence, response objects, sanitized errors, and SSE data.
They use no platform credentials, models or production services. See the
[fixture contract](conformance/README.md) for format details.

This verifies SDK transport compatibility, not server authorization deployment,
real model execution, distributed consumer transactions, or production engine
qualification. WebSocket audio, general conversation memory/operation/reminder
extensions and automatic consumer ACK orchestration are outside these facades;
existing TS/Java extension transports remain available.
