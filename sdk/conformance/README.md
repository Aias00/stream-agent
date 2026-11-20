# Shared v1 SDK conformance fixtures

`v1.json` contains synthetic data only. Java and TypeScript tests read this same file; neither runner should copy expected protocol values into a separate fixture. `format_version` versions this test format, while `protocol_version` selects the platform protocol.

The top-level `binding` is the caller's trusted, pinned capability contract. `schema_hash` is SHA-256 over the UTF-8 bytes of `output_schema_json`; the latter is canonical JSON of `output_schema`. SDK result validation binds the receipt to this hash and exact capability version. The SDK must not replace the caller's binding with values supplied by an HTTP response. Business DTO / schema validation and business persistence remain the host application's responsibility.

Each case has `id`, `kind`, `input`, and `expect`:

| Kind | Input and assertions |
|---|---|
| `task_receipt` | Validate `body` against the top-level binding and `expected_task_id`. A null expected ID means first submission: accept a valid server task ID and persist it. Unknown task / validation states fail closed. |
| `result_receipt` | Validate `body.task_id`, exact string version, `validation=VALIDATED`, and pinned `schema_hash` before returning `data`. |
| `recovery` | Decide from a durable operation snapshot; `request` and `idempotency_key` were saved before submission. `has_result` means a locally persisted formal result, not preview text. The local `UNKNOWN` submission state is supported only while `task_id` is absent; it is not a future platform task state. |
| `sse` | Decode each `chunks_hex` element into bytes and feed chunks in order. `max_frame_bytes` is a test-specific bound, not a production default. `expect.frames` contains complete parser frames with raw string `data`; these framing fixtures need not contain protocol JSON. EOF without an empty line never delivers an incomplete frame. Malformed or unfinished UTF-8 fails closed. |
| `transport` | `wire` is the ordered HTTP script: assert method/path/body/extra headers, then produce `response`. `network_error` means the submission outcome is unknown. `identity` is immutable host-owned request context; all calls retain it. No actual requests or credentials are required. |

Recovery actions are language-neutral assertions: `SUBMIT_SAME_KEY`, `RESUME_TASK`, `READ_RESULT`, `RETURN_RESULT`, `REJECT_TERMINAL`, `REJECT_VALIDATION`, and `REJECT_STATE`. A runner may map these to its SDK's local types. Terminal failure and unknown state must never allocate a new task. A completed task without a locally validated result still needs formal result validation. `post_count` counts every HTTP POST, including an explicit cancel; it does not authorize automatic retries after arbitrary HTTP errors.

Task IDs use canonical lowercase UUID text, matching the server's generated IDs and the OpenAPI UUID format. Do not case-normalize a received ID or cursor: reject uppercase / non-UUID values instead of changing the persisted task binding. Capability IDs, versions, business identity values, and idempotency keys retain their own case-sensitive protocol rules.

For SSE cases with `input.delivery=true`, exercise the SDK **with** a small host transaction fixture, not only its parser:

1. Validate the initial cursor's task ownership before opening the stream.
2. Skip already committed event IDs before delivering to the host.
3. For each newly delivered event, consume one `commit_outcomes` boolean. Only `true` persists both the event and cursor. `false` throws `COMMIT_FAILED` and leaves the previous cursor intact.
4. Do not read/commit the next event until the host callback succeeds. `delivered_count` counts attempted callbacks, including the failed one; `expect.frames` describes the parsed frames encountered before stopping.
5. `cancel_after_frames` stops local observation after that many successfully committed frames. It does not POST `/cancel`. Explicit remote cancellation is a separate transport case.

`accepted=false` means the operation must reject. `error` is a stable semantic category; tests may map language-specific exception types to it. Do not require matching provider error text or expose response bodies, API keys, material text, or credentials in SDK exceptions/logs. `READ_BUDGET` covers a client read limit; `INVALID_CURSOR`, `INVALID_UTF8`, `CONTRACT_MISMATCH`, `AUTHORIZATION`, and `COMMIT_FAILED` identify independent failure boundaries.

The 410 case retains the original task and contract, reads task state and the formal result, and never submits again. It must not manufacture an acknowledged cursor for history that was not consumed. Local pause / timeout / disconnect is likewise distinct from cancelling the durable server task.

These fixtures cover transport and recovery contracts, not actual model calls, service authentication deployment, or business DTO validity. Both SDK runners should report which case IDs they consume; unsupported categories must be explicit rather than silently counted as passing.

## v2 platform fixture (three-language transport contract)

`v2-platform.json` is separate from and does not replace `v1.json`. Its
`format_version=1` describes this fixture format; `protocol_versions=["1","2"]`
identifies the route protocols. It groups task/WorkItem calls together with context
resources, task delivery tools and application conversations. All data, identities,
keys and bodies are synthetic. No record grants real execution authority.

Each case has a unique `id`, public facade `group`, public camelCase `operation`,
and ordered `args`. Python maps camelCase method names to snake_case. Delivery
cases specify `protocol=1|2` explicitly. `request` contains the expected method,
exact path including query, JSON body (null means **no body**), and headers.
Headers omitted from the request contract, including Idempotency-Key,
Last-Event-ID and Content-Type, must be absent. A key-only conversation input
submission is deliberately different from a JSON command.

`response` supplies status, headers and either a JSON `body`, malformed `raw_body`,
or incremental SSE `chunks_hex`. `expect.body` is the complete returned object,
including nested recovery evidence, pagination next_cursor, operation status,
UNKNOWN effect and optional synthetic reconciliation fields. No adapter may drop
these fields through a narrowed DTO. The recovery decision fields follow the
actual `RunRecoveryDecisions.read` snapshot; the fixture does not create a new
recovery read endpoint. Optional reconciliation fields test lossless handling,
not a guarantee that every server version emits them.

`expect.error` requires a transport/HTTP failure; status/reason/retryable and
retry_after_seconds are asserted when present. TypeScript milliseconds are
converted to seconds for the common assertion. Its HISTORY_UNAVAILABLE maps to
HTTP_ERROR/410. Java event calls retain non-200 HTTP status without emitting SSE
frames; JSON errors use PlatformHttpException. Error messages must not contain
the synthetic credential or upstream diagnostic. `expect.local_error` cases
have no request/response and must not touch transport. Java's typed Map body
rejects a non-Map argument at the language/reflection boundary; that is equivalent
to INVALID_REQUEST before HTTP.

`expect.frames` requires the real event transport plus the SDK's bounded SSE
parser: compare event, id and raw data strings, retain multiline/Unicode text,
and never emit the unfinished final frame. Initial streams omit Last-Event-ID;
resumed streams retain the exact committed owner cursor. Cross-owner, zero and
overflow cursors must fail before connecting. No SSE closure or history error
may POST cancel, submit another task, or ACK a delivery.

The current fixture also covers key lengths 0/128/129 and valid leading
punctuation, conversation text 4,000/4,001 UTF-16 units, a full multi-byte context
upload, WorkItem page limits 1/50/100 and rejected 0/101, plus 400/401/403/404/409/
410/413/429 responses. Business-schema value validation remains server/host-owned;
request-shape tests are not claims of live service behavior.

All standard SDK suites actually read this shared file. TypeScript uses injected
fetch and asserts redirect rejection; Java/Python use loopback HTTP servers and
capture server-side assertion failures. Runners consume every case and fail on
unknown groups/operations. Existing v1 conformance and Python capacity/pressure
suites remain intact. See [the SDK route guide](../platform.md) for public entry
points, limits, durable host responsibilities and known protocol scope.
