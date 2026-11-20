# Pi isolated runtime acceptance

This image supports a **default-off Linux execution trial**, not a production-ready backend.
The Java Pi adapter uses the local process trial path by default; the explicit Linux container
execution option and its acceptance results are documented below. Do not remove its local-trial
opt-in or point the process command at `docker run`: its loopback model/MCP URLs are not
reachable in a network-disabled container, and killing a Docker CLI does not kill its container.

Build with an operator-reviewed, digest-pinned Node 24 base (no implicit base image):

```sh
docker build --build-arg NODE_IMAGE='node:24-bookworm-slim@sha256:REVIEWED_DIGEST' \
  -f integrations/pi/container/Dockerfile -t streamagent-pi:1.5.2-isolation integrations/pi
docker image inspect --format '{{.Id}}' streamagent-pi:1.5.2-isolation
python3 integrations/pi/container/smoke.py --image sha256:IMAGE_ID
```

Run from repository root. The image uses the existing exact Pi 1.5.2 npm lockfile,
ignores install scripts and verifies the CLI version during build. Builds require registry
access; acceptance uses locally installed images (`--pull=never`) and makes no model calls.
The Node base digest is a deployment choice: review and rebuild for security updates.

The smoke test verifies actual Docker runtime behavior:

- Pi version and offline RPC handshake, without prompting a model;
- UID 10001, no capabilities, no-new-privileges;
- read-only root, writable bounded /tmp with nosuid/nodev/noexec;
- no network except isolated loopback, no host bind mounts or Docker socket;
- 512 MiB memory, no extra swap, one CPU, PID limit 32 and file descriptor limit 256;
- daemon-side forced removal of a running named container and no residual container.

These are initial acceptance values, not measured production sizing. The test expects
Linux containers with cgroup v2 (including Docker Desktop's Linux VM), fails if the policy
is unsupported, and does not silently weaken restrictions. No privileged mode or host
network fallback is provided. The host test runner needs Docker access; the child does not.

## Required before backend activation

1. Provide only per-Run authenticated model and MCP channels across the isolation boundary.
   Prefer a constrained relay; do not expose unrestricted host networking or vendor secrets.
   macOS Docker Desktop cannot be assumed to support bind-mounted host Unix sockets.
2. Bind container identity, daemon identity and ownership to durable Run/epoch records;
   reconcile by daemon identity after Worker loss, and never infer termination from CLI exit.
   Reuse SandboxExecutions.beginEngine and the existing physical cleanup protocol;
   bind the actual startup path before enabling the backend.
3. Validate deadlines, cancel, daemon outages, OOM, PID exhaustion and cleanup recovery with
   the actual Pi Worker path; verify owner checks before destructive cleanup.
4. Measure real PR workloads, then choose CPU/memory/tmpfs/PID/concurrency thresholds.
5. Review image vulnerabilities, attest the deployed digest, and validate on the production
   Linux host. Docker Desktop smoke is not multi-host or production security certification.

## Fixed socket transport foundation

`EngineSocketRelay` accepts connections on an owner-private (0700) directory socket (0600)
and forwards only to one constructor-fixed loopback TCP endpoint. Four concurrent connections,
16 KiB copy buffers and a three-second connect timeout bound admission and buffering. Closing
it closes both directions, active connections and the listener. It does not choose destinations
from request bytes or inject credentials. Model/MCP authorization remains at the existing servers.
The backend owner must close the relay on deadline, cancellation, fencing and shutdown; the relay
alone does not implement durable lifecycle or timeout an established model stream.

`socket-relay.mjs` provides the container-side counterpart: a loopback listener forwards only
to the specified mounted Unix socket, with four-connection admission and bounded stream buffering.
It is transport code, not a Pi extension or a replacement MCP client; Pi still uses builtin:mcp.
The module is included and tested in the image but is **not yet wired to Pi startup**.

Java tests verify half-close/full Unicode response, connection cleanup, remote/shared-directory
rejection and missing/revoked model-token rejection through the socket. Node tests verify a
large Unicode payload and invalid endpoint rejection, also executed inside the Linux image build.
Host-to-container mounted socket validation remains pending on Linux. Docker Desktop acceptance
only validates the module inside its Linux VM; it does not prove macOS host socket mounting works.

## Engine ownership registration

Migration V102 adds nullable unique engine_key to the shared physical sandbox table. Existing
tool rows keep NULL; engine rows use Run ID + epoch. `SandboxExecutions.beginEngine` commits
STARTING ownership under the Session lock and current Run fencing before any container launch.
It rejects expired/fenced owners, invalid backend identity/budget and duplicate attempts under
the same epoch. The existing call_id column contains an internal unique physical attempt ID;
no agent_tool_call or agent_tool_permit row is fabricated. Engine startup authorization and
capacity admission must still happen in the Worker, not through this internal journal method.

Reconciliation reuses existing backend identity checks, label validation, immutable container
ID removal, SQL cleanup lease/token and retry behavior. It protects active Run owners and
recovers lost/expired owners. The engine deadline is recorded; it is not yet an independent
hard wall-clock reaper for an otherwise live Run. Registration/recovery initially existed as acceptance-tested building blocks; the managed
launcher and scheduled engine reconciler are now available under explicit trial flags below. Do not claim that registering a row automatically launches or schedules cleanup.

The opt-in `EngineContainerRecoveryTest` uses PI_TEST_CONTAINER=sha256:... and a real local
Docker daemon: a live owner is protected; expiring the Worker lease allows removal and CLEANED.
It never contacts a model, GitHub or an existing service database.

## Managed offline startup and recovery trials

`EngineContainerLifecycle` now creates and attaches the fixed offline Pi RPC entrypoint in a
network-disabled container. It registers ownership before Docker I/O, captures the immutable ID,
rechecks Run ownership before attach, and removes via the existing identity-checked Docker cleanup.
Only an already-local `sha256:...` image ID is accepted; no pull, arbitrary command, mount or
fallback network is exposed. This offline start method does not load model/MCP socket configs; the separate channel-aware
method and Pi Worker transport are described below.

An optional Worker bean can run the recovery scanner without enabling the local Pi process backend:

```properties
agent.execution.pi.local-trials-enabled=true
agent.execution.pi.container-trials-enabled=true
agent.execution.pi.container-image=sha256:YOUR_LOCAL_IMAGE_ID
agent.execution.pi.docker-binary=docker
agent.execution.pi.container-recovery-delay-ms=2000
```

Defaults remain off. Scan delay must be 100–60000 ms. Each scan handles at most four engine rows
for the recorded daemon; a single-flight virtual-thread scan keeps Docker I/O off the shared
scheduler. No model execution backend is registered by this configuration. Normal stop and
monotonic deadlines persist an immediate cleanup request; deletion failures retain the shared
retry backoff. Expired Worker leases remain recoverable after process loss. Lifecycle close
attempts cleanup; daemon outages cannot be declared successful and require later recovery scans.
The Docker CLI must address one stable daemon, not a load balancer or a mutable user context.

Real Docker tests now exercise managed Pi RPC startup/handshake, immediate close/removal,
monotonic deadline removal while the Run is still live, and lost-owner recovery. Model/MCP
socket mounting, resource-tool traffic and full Worker model execution in this backend remain
pending; these are **offline lifecycle trials**, not production readiness.

## Channel-aware startup (Linux integration pending)

The image includes `container-entry.mjs`. It reads a deployment-owned manifest containing only
`model: {name, token}` and optional `tools: {token, names}`. It rejects unknown fields, URLs and
non-resource tools, opens the fixed model.sock/mcp.sock endpoints, writes private Pi models.json
and mcp.json under bounded tmpfs, then starts real Pi with official builtin:mcp/direct exposure.
No vendor endpoint or vendor credential enters the child. Child stderr is drained, not copied
into user output; the RPC stdout remains clean. The optional system-prompt.txt remains separate.

`EngineContainerLifecycle.startWithChannels` can mount a fixed /run/streamagent directory
read-only and use that entrypoint. It is Linux-only and requires an absolute real directory
owned by UID 10001, mode 0700; entries must be owned by that UID with mode 0600, have exact
allowed names/types and fit size bounds. It rejects symlinks, extra files, relative paths and
comma-delimited mount-option injection. The Worker deployment must run as the designated UID.
The daemon must be local to that Linux host; a remote daemon's path is not the Worker path.
There is no host-network or broad-directory fallback.

The model-only and model→official MCP→resource_read→model paths are tested with real Pi and
local fake HTTP services bound to Unix sockets, including inside the Linux image build. Large
Unicode transport, malformed manifest and unauthorized tool tests also pass. These tests do
not prove Java host socket mounting on Linux or actual RunWorker integration. The old offline
entrypoint remains the default. No application can activate this channel method through API
configuration, and the production execution engine remains unswitched.

## Worker transport wiring (opt-in Linux trial)

`PiProcessEngine.withProcessTransport` retains the existing RPC parser, Worker-owned tool calls,
usage events and result processing, replacing only physical launch/stop. `PiContainerRuntime`
creates private model/MCP socket relays from the current grant, writes the fixed manifest and
separate system prompt, resolves and checks the active Run/epoch, and invokes startWithChannels.
Cancellation closes grants, tool transport and socket connections before container cleanup.
A missing transport handle fails; it never retries by launching a host process. All fluent
configuration copies retain the transport. Only confirmed daemon cleanup counts as stopped.

Additional deployment opt-in, **not enabled on the current macOS host**:

```properties
agent.execution.pi.enabled=true
agent.execution.pi.local-trials-enabled=true
agent.execution.pi.container-trials-enabled=true
agent.execution.pi.container-execution-enabled=true
agent.execution.engines.enabled=true
agent.execution.engines.allowed=pi@1.5.2
agent.execution.engines.stop-stage-ms=3000
```

The normal Pi node/CLI absolute paths and exact version probe, working root, default model,
observe-only accounting and immutable container-image settings remain required. The deployment
Worker must run on Linux as UID 10001, with a short private working root so Unix socket paths
fit the host limit, and access to one local stable Docker daemon. Stop-stage timeout must be
3000–5000 ms to cover identity-checked daemon cleanup; the native 500 ms default is rejected.
Unsupported platforms/configurations fail at startup, not by falling back to the host engine.
This feature still requires explicit local trial opt-in and is not a production-ready sandbox.

Acceptance distinguishes tests of the transport seam (a local protocol fixture, not isolation)
from existing native real-Pi HTTP/Worker/resource tests and the separate Linux image model/MCP
tests. The full Java RunWorker→Linux mounted socket→container→model/MCP→result chain now passes
in a disposable Linux Worker inside Docker Desktop's Linux VM. This is not production host,
real-provider, multi-host or fault-load qualification.

## Reproduce full Linux Worker acceptance

The standalone harness runs the existing HTTP/SSE and published resource tests with container
execution enabled. The H2 profile requires 5 initial tests; MySQL requires 13 including store guards, contention and cleanup faults. A separate JVM runs two container-fault tests (SIGKILL and verified OOM). None may be skipped. It validates actual ToolEngine,
Git snapshot evidence, ToolLedger and cross-application resource rejection as well as HTTP
idempotency/replay/cancel. The fake model servers bind only inside the test Worker. No vendor,
GitHub or production database request is made.

From repository root, first compile tests and produce a test JAR classpath (Java 21/Maven):

```sh
mvn -Dfrontend.skip=true -Dgrpc.codegen.version=1.78.0 -DskipTests test-compile
mvn -Dfrontend.skip=true dependency:build-classpath -Dmdep.includeScope=test \
  -Dmdep.outputFile=/tmp/pi-linux-classpath.txt
python3 integrations/pi/container/acceptance/run.py \
  --classpath /tmp/pi-linux-classpath.txt \
  --runtime-image streamagent-pi:1.5.2-isolation \
  --log /tmp/pi-linux-acceptance.log
```

Prerequisites: JAVA_HOME, a local Docker daemon, the already built runtime image and a local
ubuntu:24.04 image for initializing the disposable volume. Build the harness with enough free
Docker storage; it adds a JDK, Docker CLI, Git and test JARs. Network is needed for test image
build dependencies, never for model evidence. The harness uses test-only JDK/CLI image tags;
pin their digests when adopting this into a controlled CI pipeline.

An optional `--git-deb /path/to/git.deb --git-deb-sha256 TRUSTED_SHA256` uses a verified,
architecture-matched Debian Git package for the offline Git fixtures when apt downloads are
unavailable. Both the runner and image build verify its hash; incompatible binaries fail the
version check. It extracts the package for local Git fixture commands, not a general-purpose
Git installation with every network helper. The actual local acceptance used Debian bookworm
arm64 Git 2.39.5 with hash 435176549a9f5c8bbadaa126b64a036b38ea34ad9f3eb128dc40b8407a5b5620.

The runner copies only compiled classes and dependency JARs, creates an owner-specific Docker
volume and test image, detects the daemon socket's numeric group, and runs Worker UID 10001.
Only this trusted test Worker receives Docker socket access; Pi children receive only their
read-only private channel directory. The volume's native Linux daemon path is mounted at the
same absolute path in Worker/child. Docker requires rslave propagation for sources under its
data root; this receives host-side mount changes but does not propagate child mounts outward.
No arbitrary/shared host root is mounted. The existing private-directory/entry validation still
applies. The runner tears down only its own resources and matching child channel mounts.

Logs are mode 0600 and are not printed wholesale (Spring/test diagnostics may contain generated
credentials). The runner's clean summary is `LINUX_PI_ACCEPTANCE tests=3 succeeded=3 failed=0
skipped=0`. Linux VM acceptance does not justify automatically removing the trial opt-in or
switching a production PR workload. MySQL full-chain and killed-Worker cleanup now pass (see below). Real-provider, business-task
resumption, multi-host and broader failure-load acceptance remains required.

The reproducible runner has now also passed all three tests and automatically removed its
Worker, matching child containers, test volume and image. It checks for at least 512 MiB free
Docker writable storage after building. On a small dedicated development daemon,
`--prune-build-cache` explicitly releases unused default-builder cache first; this optional flag
is broader than the runner's own resources but does not remove service images or data volumes.
It is not enabled implicitly. Increase the daemon disk or free caches before retrying a storage
preflight failure; do not interpret it as a provider or model failure.

## MySQL and killed-Worker acceptance

Use the same runner with `--database mysql --crash-recovery`. A locally installed mysql:8.4
image is required; its immutable local ID is resolved before launch. The runner creates an
internal Docker network and MySQL with a 512 MiB tmpfs data directory, never publishes a port,
and uses fixture-only root credentials. The HTTP tests use that dedicated schema; the resource
test creates/drops its own random schema in the same disposable database server.

```sh
python3 integrations/pi/container/acceptance/run.py \
  --classpath /tmp/pi-linux-classpath.txt \
  --database mysql --crash-recovery \
  --log /tmp/pi-linux-mysql-crash.log
```

The optional Git-package/cache flags above remain available. Fault acceptance requires MySQL;
H2 in-memory storage cannot survive killing its JVM. The crash fixture is not part of ordinary
Surefire discovery: it waits indefinitely only when explicitly selected by the harness. It
starts an actual HTTP Task/RunWorker/Pi/model request and writes readiness metadata without
API keys to a private file. The harness verifies the Pi container is running, kills the Worker
with SIGKILL, checks exit code 137 and saves its diagnostics only in the private test log.

A separate JVM reopens the durable MySQL state, protects an unexpired owner, waits for natural
lease expiry and runs the same physical cleanup scanner. It asserts immutable container
identity, CLEANED state, container absence and unchanged model/tool record counts. This does
not start a model Worker and cannot be reported as successful business-task resumption.
The original external-engine automatic replay gate remains conservative.

Actual run result: all three MySQL end-to-end tests passed, followed by
`LINUX_PI_CRASH_RECOVERY cleaned=true replayed_model=false replayed_tool=false`.
The runner removed the crash Worker, recovery Worker, matching Pi children, MySQL server,
internal network, volume and test image. Original H2 HTTP/resource tests still pass. These
results are single Linux VM/daemon acceptance, not multi-host or real-provider load certification.

## Automatic model-stage recovery after Worker loss

A deployment-owned ExecutionEngine proof now defaults to false. Pi returns true only with the
real PiContainerRuntime transport. Before persisting MODEL_RETRYABLE, RunWorker also requires
the standard pure Context/Skill/ModelBudget/processor preparation proof and text-only input.
The existing lease recovery logic may then repeat a model call even with previous model history,
but only with no tool history, no committed output, valid authorization/deadline and available
restart budget. Read-only tool history also blocks this initial implementation. Native/local
Pi and other engines retain their existing conservative rules.

Recovery reuses the Task and Run, increments the fenced execution epoch and makes a new model
request. It does not resume the provider's internal generation or erase earlier attempts.
Previous call records remain; missing usage remains unknown, not zero. Stale owner writes are
still rejected. These are automatic framework rules, not an application permission toggle.

The MySQL harness now runs 11 regular tests: 3 full container chains, 4 parameterized H2/MySQL
store guard cases and 4 contention cases. Its crash phase checks physical cleanup without replay first, then starts a
fresh real Spring Worker with a successful local fake provider and verifies the original Task
completes. The resume fixture issues a new fixture API key internally; readiness metadata has
no keys. It asserts the same Task, advanced epoch, one recovery, two retained model records,
zero tool records and two CLEANED container records. This extra phase must pass exactly one
JUnit test and prints LINUX_PI_TASK_RESUMED with its evidence summary.

The --database mysql --crash-recovery command above has passed this complete sequence, including
actual SIGKILL and natural lease expiry, and automatically removed its test resources. The
standalone physical reaper still does not run model work; business resumption happens only in
the following Spring Worker phase. This is not tool-checkpoint recovery, real-provider load
qualification or production activation.

## Competing recovery processes and Workers

Add `--competing-workers 2` to `--database mysql --crash-recovery`. This is opt-in and rejects
use without crash acceptance. Two separate cleanup JVMs synchronize via a private-volume
barrier after the original lease expires, then compete for the SQL cleanup lease. Both wait
for durable CLEANED/absence and verify unchanged model/tool history. Two actual Spring Workers
then boot concurrently against the same crashed Task; each independently verifies the final
result, one recovery, exactly two retained model calls and two cleaned physical attempts.

The regular MySQL suite includes deterministic barrier races on independent database executors:
only one expired-Run recovery and one subsequent claim succeed; stale-owner renewal, text delta
and final output are fenced; same Run/epoch engine registration is unique. These run on both H2
and MySQL. The competing-process profile has passed all 11 regular cases, both physical reapers
and both Spring resumers, and removed its containers, private network, volume and test image.

This qualifies multi-process contention on one Linux VM/daemon. It does not certify multiple
hosts/daemons, a network partition with a still-live old Worker, concurrent business-tool scope
isolation under load, real providers or production capacity. The stale-output assertion is a
SQL fencing test, not a network packet-delay simulation. No production configuration changed.

## Container failure and cleanup-transport faults

Every harness run now also selects two real-container cleanup tests. A private executable
wrapper temporarily rejects the cleanup client's daemon probe or reports another daemon ID.
It never stops, redirects or reconfigures the real Docker service. Failed confirmation must
remain CLEANUP_PENDING, preserve backend_unavailable/backend_mismatch and respect actual retry
backoff. Restoring access must eventually record CLEANED and verify absence of the immutable ID,
even while the Run lease is still valid. Backend-unavailable means identity verification could
not complete; it is not proof that a daemon actually stopped.

A separate Spring fixture kills Pi during an in-flight model call, asserts public
EXECUTION_ENGINE_EXITED, upstream cancellation and eventual cleanup, then completes a new Task
on the same Worker. The isolated JVM avoids sharing/closing another fixture's fake provider.
The failed Task remains failed; this is failure containment, not model-only lease-loss recovery.

RunWorker now publishes finite EXECUTION_ENGINE_* codes for startup, exit, protocol,
backpressure, extension, deadline and unconfirmed stop failures. Existing recognized provider
failures retain priority. Error messages never include raw subprocess/provider diagnostics.
The error code alone does not claim physical cleanup; inspect its independent durable ledger.
Task/OpenAPI error fields remain strings, so existing SDKs need no enum change.

Acceptance: 53 local tests passed; MySQL's 13 initial tests and the one container-kill HTTP
fixture passed, followed by both cleanup processes and both Spring resumers under
--competing-workers 2. These injections do not certify OOM, actual daemon power loss/restart,
network partitions, multiple physical hosts or real-provider/load performance. No production
settings changed.

## Verified memory exhaustion

Exit 137 alone never means OOM. Pi's container transport inspects fixed, read-only Docker
state before removal, verifies daemon identity/immutable ID/execution and backend labels, and
uses EXECUTION_ENGINE_OOM only for a stopped container with OOMKilled=true. Missing/mismatched
or unavailable evidence falls back to EXITED. No raw stderr, environment or full inspect output
is collected. Trace carries the bounded engine.failure.code; SDK error fields remain strings.

A truncated RPC frame may be the consequence of OOM. A confirmed physical OOM takes precedence
over its protocol/IO symptom; without confirmation, PROTOCOL remains. Two local protocol fixtures
cover that distinction, including a plain exit 137 that must not fabricate OOM evidence.

The Linux fault fixture checks the selected Task's container has 512 MiB memory and swap caps,
a private PID namespace and no privileged mode before any pressure injection. The trusted
harness raises that container's PID 1 OOM score and touches memory inside the same cgroup,
while observing only that container's Docker oom events. Agent/model tools do not gain exec or
Docker privileges. Actual kernel OOM, public OOM code, upstream cancellation, cleanup and a
healthy subsequent Task all passed. Ordinary SIGKILL still produces EXITED.

Current result: 24 local regressions, 13 regular MySQL cases, both standalone container-fault
cases and both recovery/resume processes passed. The script cleans its test resources. This
is bounded memory fault acceptance, not normal-workload sizing, PID exhaustion, actual daemon
reboot, multi-host/network-partition qualification or production activation.
