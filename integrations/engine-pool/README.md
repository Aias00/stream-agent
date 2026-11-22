# Plan B process supervisor and Java pool candidate

This is the new engine-neutral **process-isolated** host primitive. It does not change
or start the legacy Pi pool. Importing it has no side effects; `createSupervisor()`
rejects with `DISABLED` unless explicitly enabled by its startup owner. Defaults are
two slots and 300 seconds of idle time. Stage 2 adds a separate default-off Java
pool/SQL ledger and fixed container entrypoint. Business scheduling, lease retry,
model permission and vendor qualification remain outside the supervisor. No deployment
or production activation is supplied by this development candidate.

## Startup and partition contract

The startup owner supplies a private real directory (`0700`, current UID), a UUID
`hostId`, decimal positive signed-64-bit `hostGeneration`, an immutable partition
fingerprint, and a trusted `buildLaunch(context)` factory. The factory returns an
absolute executable/argument array and explicit string environment, bounded to 32 KiB.
It must only prepare a fixed, reviewed engine entry point; it must not start processes
or perform business work. It is bounded by the startup deadline. The factory is never
selected or configured by a control request. The command array and environment are
copied before asynchronous launch. Parent environment, Node options and parent IPC
are not inherited by the engine. No `process.chdir()` or global environment mutation
occurs.

`partitionFingerprint()` includes tenant, client, business identity, capability,
definition/version, grants, scopes, tools, model route, engine/image, immutable engine
configuration and resource configuration. Pass fully resolved immutable config and
non-secret grant identities/scopes, never bearer tokens. Array order is conservative:
a different order loses sharing rather than widening it. Java must derive and check
the same complete partition before admission and enforce existing tenant/client/model
quota ceilings. This library does not grant admission around those ceilings.

`dedicatedNamespace` defaults to true and requires Linux with only PID 1 and this
supervisor present initially. Production must retain that dedicated PID namespace;
no `--pid=host`, sidecar processes, shells, or shared namespace. `false` exists only for
local synthetic tests, is labelled `LOCAL_SYNTHETIC_ONLY`, and cannot support a native
Linux qualification claim. Darwin census uses real `ps` PID/PPID/PGID/start data; its
start-time precision is insufficient for native Linux identity qualification.

An exclusive `host.json` marker prevents reopening a used root, even with a newer
host generation. A restart is `UNKNOWN_RECOVERY_REQUIRED`: Java must reconcile its
fenced durable leases and retire the old owned host; no blind replay or reset occurs.
`state.json` and the latest physical receipts are diagnostics, not a replacement for
the Java lease ledger. Host and slot identity must be checked again in authoritative
Java CAS/release/settlement operations.

## Private control plane

`root/control.sock` accepts one UTF-8 NDJSON control frame per connection. A request
has exactly these common fields:

```json
{"v":1,"op":"status","hostId":"00000000-0000-4000-8000-000000000001","hostGeneration":"1"}
```

`status` and `drain` use only the common fields. `start` and `stop` additionally require
`slot` (0 or 1), decimal string `leaseGeneration`, UUID `runId`, and the 64-character
lowercase SHA-256 `partition`. Executable, environment and path request fields are
rejected. Old host generations, old slot generations and mismatched runs cannot
signal a process or release a newer incarnation. Reading an old matching last receipt
is idempotent; its original identity remains in that receipt.

Requests are bounded to 4 KiB; responses to 32 KiB; both open control connections and
unfinished control operations to 16. Incomplete headers expire after 3 seconds and
inactive control sockets after 15 seconds. A full or draining slot is rejected
immediately; it does not enqueue work. Failed accepted starts consume their generation.
The identity census retains at most 128 identities per active slot; exceeding it
quarantines the host rather than silently dropping cleanup proof.

Before start, Java prepares these private, symlink-free directories:

```text
root/tasks/<slot>/<leaseGeneration>/
  channels/      # independently mounted RunModelProxy/EngineToolServer channels and manifests
  workspace/     # per-run cwd
```

The supervisor creates separate `home`, `tmp`, and `state` beneath its generated
`root/r-<slot>-<leaseGeneration>/`. The factory receives all those paths and run
identity, with no request-supplied paths. Generation strings and socket paths are
validated, including the longest generated model-channel path. Every Unix socket
path must fit 103 UTF-8 bytes. Java must validate any additional engine-specific
socket paths in full as well.

## Per-run ACP transport and lifecycle

A successful start returns a randomly named private `dataPath` and the full fenced
identity. That socket accepts one attachment. Its first byte is ordinary ACP JSON-RPC,
with no supervisor header, control event, or interleaved diagnostic record. The host
preserves whole NDJSON bytes with a 1 MiB frame cap, 2 MiB queue cap and stream
backpressure. Invalid UTF-8/JSON-RPC, partial final frames, disconnects and attachment
timeout stop only that run. A second attachment cannot replace or replay the first.
No legacy private `pi_event` adapter is wired by this module. `acp-worker.mjs` wraps
the existing engine-neutral `acpx-container-bridge.mjs` in bounded JSON-RPC notifications
(`streamagent/acp-bridge`, `params` is the established bridge command/event). The child
acpx connection speaks standard ACP; Java reuses `AcpBridgeProtocol` and all four
settlement layers. Private control requests/physical receipts never enter that stream.

Each slot owns a separate detached trusted guard process group. The engine and its
ordinary descendants inherit that group. The guard never imports engine code and
never receives business prompts over its private IPC channel. ACP goes through
stdio; control and authority go through Node's separate private IPC descriptor. A
stop sends the live guard an IPC instruction; the guard calls
`kill(-process.pid, SIGKILL)` on **its own still-live group**. The supervisor never
signals a stored PID or negative saved PGID. Losing supervisor IPC also self-kills
that group. Losing the guard unexpectedly produces UNKNOWN, not a fallback PID kill.

Cleanup independently samples the actual OS process tree/group. Linux uses `/proc`
PID/PPID/PGID/start ticks, includes zombies, accounts for both peers, and treats any
unexplained namespace process as unproved. Cleanup requires two stable empty samples
after guard exit. A stale census cannot classify a previous slot incarnation as a new
unexplained peer. Group escape, identity ambiguity, census capacity overflow or failed
cleanup quarantine the host. There is no kill by an escaped child's remembered PID.
Its evidence stays, new admissions stop, and healthy peers can finish naturally.
Graceful `close()` refuses active healthy guards; it can retire control after peers
finish and UNKNOWN guards exit, without claiming unknown children are gone. Java
owns exact-container disposal after draining/reconciliation.

On normal engine exit, ordered stdout EOF and bounded output flushing precede
physical cleanup, so an IPC exit notification cannot truncate a final ACP result.
Age/task-count/idle retirement merely sets `DRAINING`; it never kills healthy peers.
Explicit run stop, ACP disconnect/protocol failure and lost authority remain separate
physical termination triggers.

During execution, stderr is private to the runtime and capped to 64 KiB; excess is
drained and recorded as truncated. The final bounded diagnostic remains at
`stderr-<slot>.log`, hash-bound in that slot's last physical receipt. Java must archive
that artifact/receipt before admitting the next lease of the same slot. Runtime
HOME/tmp/state are removed only after physical proof. UNKNOWN keeps its runtime as
well. Java's task/channel mounts are never removed by this supervisor: remove them
only after grants, model/tool observations and four-layer settlement have closed.

Every receipt says `physicalOnly: true` and `JAVA_AUTHORITY_REQUIRED`. A clean process
group, ACP end-turn, guard exit or model cancellation is **not** task success.
RunModelProxy, EngineToolServer, AcpBridgeProtocol and AcpSettlementVerifier plus the
fenced durable Java lease/epoch remain authoritative. No business retry/publication
or recovery decision is made here.

## Validation boundary

Run the fixed stage check from this worktree:

```sh
node --test integrations/engine-pool/supervisor.test.mjs
```

The tests use real processes, process groups, IPC, Unix sockets, engine/child/grandchild
PIDs, escaping descendants, actual SIGKILL exits, post-kill peer responses and actual
process-table absence. Kill/census are not mocked. They also cover cancellation,
startup/cleanup races, stale generations, backpressure boundaries, isolated per-run
state/grants/diagnostics and natural peer completion under quarantine/drain. Fixtures
have a bounded natural lifetime; escaped PIDs are never killed by test cleanup.
UNKNOWN evidence directories remain for inspection. A restricted worker cannot
replace the host's process/socket checks with fabricated success or skips.

Current qualification: implementation and synthetic/local tests only. The Java stage
has its own frozen host check. Rerun the supervisor suite after the stage 2 guard argv
identity tags; stage 1 evidence remains historical. Native Pi 1.5.2 Linux and independent
MySQL evidence belong to the qualification stage.
The other four engines remain explicitly unsupported pending native evidence.
Generic interfaces do not certify vendors. Preserve both P0 No-Go decisions and
512 MiB OOM evidence. The 1 GiB option is an experimental candidate, and no performance
benefit is claimed. This stage does not modify images, resources, production flags,
legacy 512 MiB verification or production services.

Process groups share the container OS identity. They provide process lifecycle/fault
isolation, not an adversarial same-UID security boundary. Only identical trust
partitions may share the host; stronger isolation still requires separate containers.

## Java integration (stage 2)

`EngineHostPoolSettings` reads only `agent.execution.host-pool.*`. The deployment switch
is **false by default**; disabled Spring wiring requires no database/runtime beans and
performs no pool filesystem/daemon/process I/O. Flyway's normal schema migration remains
independent of activation. The separate `V128__engine_host_pool.sql` adds a pool definition,
hosts, process slots, insert-only lease identities and separate mutable lifecycle/outcome
rows. It neither adopts nor changes `agent_pi_pool_*` records or legacy 512 MiB resources.

Physical execution rejects an enclosing transaction, so a caller cannot launch before the
lease transaction commits. Ledger-only operations remain composable/rollback-safe.
Acquisition first locks tenant/client authority, then uses `DurableStore.fenced` plus a
current locked Run read (including owner, lease and epoch), then locks bounded host/slot
rows. The explicit current read matters under MySQL REPEATABLE READ after an earlier
identity lookup. SQL uniqueness prevents simultaneous active Run/slot reuse, and the
immutable `(run_id, execution_epoch)` identity prevents blind replay after cleanup.
Host and slot generations never reset, including across container recycling. A fresh
host gets a fresh UUID/root as well as an incremented numeric generation. SQL transitions
and attempt accounting roll back together on contention/constraint failures.

The sharing partition includes authenticated `agent_api_session_scope` business tenant
and subject, client/tenant/user, immutable business-admission binding, definition/version,
client/key/Run scopes, current grants/revisions, tools, model route/credential **hashes**,
image, resources, tool-definition/schema hashes and source/config fingerprints. Caller `business_reference` is only an
additional conservative discriminator. Missing authenticated business scope falls back
to a private per-session partition. The partition is checked again on start, release and
settlement. No bearer token is written to the SQL ledger. Existing Run claim, tenant/client
limits and per-request model accounting/capacity remain authoritative; this pool creates
no business Run, permission or waiting queue. A mismatched idle host may be marked for
ordinary drain; that acquisition still returns backpressure without consuming a Run lease
or waiting for reclamation. Healthy peers are never evicted to satisfy another partition.

`EngineHostPool` implements `AcpContainerEngine.BridgeTransport`. Each lease owns an
independent grant, tool token, Unix channel directory and workspace. The fixed worker
creates a separate HOME/state/tmp and per-run loopback-to-Unix relays. It supplies an
explicit environment and the configured fixed acpx runtime, with package fallback disabled.
Only the trusted startup API sets `processGroupCleanup: false` in the bridge: this keeps
acpx's descendants inside the outer self-killing guard group. A command/data frame cannot
change this option. All other existing bridge callers retain `true`.

`AcpEngineConfiguration` selects the explicit `PooledAcpEngine` adapter only when
`agent.execution.host-pool.enabled=true`. It delegates each run to the existing ACP
engine with the concrete fenced pool as its transport, preserving proxy/tool/protocol
and settlement behavior. Disabled deployments retain their existing ACP transport
selection and validation. Unsupported pool profiles/versions fail before proxy/runtime
bean creation. Both the global engine switch and exact `pi@1.5.2` allowlist entry are
required, and combining the new pool with the legacy Pi engine/pool or an external ACP
socket is refused. The default-off review example is
[`java-integration.properties.example`](../../docs/evidence/engine-multiprocess-pool/java-integration.properties.example).
It is documentation, not an activated deployment configuration.

The Java pool transport independently bounds and strictly decodes its control replies
and per-run JSON-RPC envelopes, including UTF-8, duplicate keys and trailing JSON.
Private control/cleanup frames cannot be interpreted as ACP data. Read and write remain
independent so a blocked ACP reader cannot prevent cancellation/start writes.

Before accepting Java success, the transport independently re-reads the actual host grant and tool-ledger
observations, invokes `AcpSettlementVerifier`, and persists the fenced evidence hash/outcome.
It rejects a caller-provided success snapshot that disagrees with the live grant. Physical
cleanup remains separate: the supervisor's generation-bound receipt, an independent Docker
process/group census and exact resource/image/label verification are required. Java archives
the receipt and capped stderr before freeing that process slot, revokes grants/tool channels,
and checks that model requests have stopped. Unknown cleanup quarantines the host and never
stops healthy peers for retirement. SQL heartbeat runs independently of bounded physical
cleanup/census, so a slow stop cannot expire a healthy peer's host authority. Normal recycling requires zero active leases. Exact
container absence is checked twice; only the exact owned root is removed, and private per-host
evidence moves to `<root>/archive/<hostId>`. This audit archive is retained for origin review;
there is no broad cleanup/prune or deletion of unknown roots.

A replacement controller does not adopt a predecessor's host. Expired authority becomes
UNKNOWN, retaining active identities and unset settlement; current exact-host absence proof
is required to reconcile it. No success, no-side-effect proof, replay, publication or recovery
decision follows from physical absence alone.

Configuration defaults/bounds:

| Property suffix | Default / boundary |
| --- | --- |
| `enabled` | `false` |
| `max-hosts`, `max-slots` | `1`, `2`; bounded to 4 hosts and 2 process slots |
| `idle-ms`, `max-age-ms`, `max-tasks` | 300000, 3600000, 100; retirement drains peers |
| `lease-ms` | 15000; expired hosts cannot be renewed/revived |
| `root` | `/ep`; existing private real UID 995 directory; full Unix paths <=103 UTF-8 bytes |
| `image` | required immutable `sha256:` digest only when enabled; `--pull=never` |
| `memory-bytes` | experimental 1073741824 only; swap total also 1 GiB; CPU=1 |
| `pids-limit` | 64; bounded 16..128; nofile=256; tmpfs /tmp=64 MiB |
| `integration-directory` | reviewed `integrations/engine-pool` directory mounted read-only |
| `bridge-script` | `/opt/engine-pool-bridge.mjs`; adjacent reviewed `integrations/engines/acpx-container-bridge.mjs` mounted read-only |
| `runtime-module` | deployment-owned existing acpx runtime path inside the image; no install fallback |

The resource verifier is independent of the legacy 512 MiB verifier and rejects OOM,
restart, memory/CPU, PID namespace, privilege/capability, network, command, source mount,
image or generation drift. Production transport requires Linux UID/GID 995, network none,
read-only root, capdrop ALL, no-new-privileges, a dedicated PID namespace and no credentials
or Docker socket mount. Only experimental `pi@1.5.2` is selectable; the other four engines
remain unsupported pending native Linux evidence.

The already-existing image must contain compatible pinned acpx runtime dependencies and a
Pi 1.5.2 standard ACP launcher available to its offline registry. This stage did **not**
inspect/pull/build any image, install `pi-acp`, wire the old private Pi adapter, or prove
those dependencies exist in the permitted image. Registry discovery alone also does not
prove native tool/extension/auth restrictions: origin must verify the actual pinned launch
argv, no builtin/extra tools, per-run state and source integrity as part of the bounded
fixture preflight. An installed adapter is not automatically a reviewed safe launcher. An unavailable runtime/launcher or one that escapes the owned
group is a failed/missing qualification step, not permission to install/build, widen the
container or silently select another adapter. The 1 GiB candidate does not overturn P0
NO_GO_BOTH, repair historical latency evidence or support a performance-benefit claim.

Stage check and worker evidence/handoff:
`docs/evidence/engine-multiprocess-pool/stage2-handoff.md`. The final candidate/actual
verifiers, origin-owned native Linux fixtures, disposable MySQL 8.4 evidence and final
qualification matrix are still required by the overall task.
