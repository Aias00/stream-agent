#!/usr/bin/env node
/**
 * Stream Agent thin ACP container bridge backed by acpx/runtime.
 *
 * Exposes a strict, bounded NDJSON protocol over Unix domain socket (--socket <path>)
 * or stdio (--stdio):
 *   Inbound:  start | cancel | shutdown
 *   Outbound: ready | delta | observation | tool_audit | settled
 *
 * Security invariants:
 * - Zero disk session state (createMemorySessionStore)
 * - Offline fail-closed agent registry (allowPackageExecFallback: false)
 * - No ACP host filesystem, terminal, or interactive permission callbacks
 * - Strict 1 MiB NDJSON frame limit and 2 MiB outbound queue cap
 * - Multi-turn segmentText reset on tool_call or messageId change
 * - Dual-guard unauthorized tool interception (aborts turn immediately)
 */

import fs from "node:fs";
import net from "node:net";
import path from "node:path";
import { pathToFileURL } from "node:url";

export const MAX_FRAME_BYTES = 1024 * 1024;
export const MAX_OUTBOUND_QUEUE_BYTES = 2 * 1024 * 1024;
export const MAX_DELTA_CHUNK_CHARS = 4096;
export const MAX_ASSISTANT_TEXT_CHARS = 65536;
const MAX_TOOL_AUDIT_ENTRIES = 256;
const MCP_TOOL_PREFIX = "mcp__streamagent__";

export function canonicalToolName(name) {
  if (typeof name !== "string") {
    return "";
  }
  const trimmed = name.trim();
  if (trimmed.startsWith(MCP_TOOL_PREFIX)) {
    return trimmed.slice(MCP_TOOL_PREFIX.length);
  }
  return trimmed;
}

export async function loadAcpxRuntimeModule(specifier = process.env.ACPX_RUNTIME_MODULE || "acpx/runtime") {
  const target =
    specifier.startsWith("/") || specifier.startsWith("./") || specifier.startsWith("../")
      ? pathToFileURL(path.resolve(specifier)).href
      : specifier;
  const mod = await import(target);
  if (
    typeof mod.createAcpRuntime !== "function" ||
    typeof mod.createMemorySessionStore !== "function" ||
    typeof mod.createAgentRegistry !== "function"
  ) {
    throw new Error("ACPX runtime module missing required exports");
  }
  return mod;
}

function parseEnvAgentOverrides() {
  const raw = process.env.ACPX_BRIDGE_AGENT_OVERRIDES;
  if (!raw) {
    return {};
  }
  const parsed = JSON.parse(raw);
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    throw new Error("ACPX_BRIDGE_AGENT_OVERRIDES must be a JSON object");
  }
  const result = {};
  for (const [key, value] of Object.entries(parsed)) {
    if (typeof value === "string" && value.trim()) {
      result[key] = value.trim();
    } else if (Array.isArray(value) && value.length > 0 && value.every((v) => typeof v === "string" && v.length > 0)) {
      result[key] = [...value];
    } else {
      throw new Error(`Invalid agent override for ${key}`);
    }
  }
  return result;
}

function sanitizeStringRecord(value) {
  if (!value || typeof value !== "object" || Array.isArray(value)) {
    return undefined;
  }
  const clean = {};
  for (const [key, entry] of Object.entries(value)) {
    if (typeof key === "string" && key.length > 0 && typeof entry === "string") {
      clean[key] = entry;
    }
  }
  return Object.keys(clean).length > 0 ? clean : undefined;
}

function buildMcpServers(mcpServer) {
  if (!mcpServer || typeof mcpServer !== "object") {
    return [];
  }
  if (typeof mcpServer.url !== "string" || !mcpServer.url.startsWith("http://127.0.0.1:")) {
    throw new Error("MCP server URL must target loopback http://127.0.0.1");
  }
  const headers = [];
  if (typeof mcpServer.token === "string" && mcpServer.token.length > 0) {
    headers.push({ name: "Authorization", value: `Bearer ${mcpServer.token}` });
  }
  return [
    {
      type: "http",
      name: "streamagent",
      url: mcpServer.url,
      headers,
    },
  ];
}

function extractErrorFields(error) {
  if (error && typeof error === "object") {
    return {
      message: typeof error.message === "string" ? error.message.slice(0, 512) : "ACP runtime failure",
      code: typeof error.code === "string" ? error.code : undefined,
      detailCode: typeof error.detailCode === "string" ? error.detailCode : undefined,
      retryable: typeof error.retryable === "boolean" ? error.retryable : undefined,
    };
  }
  return { message: String(error ?? "ACP runtime failure").slice(0, 512) };
}

class BoundedNdjsonWriter {
  constructor(writable, onQueueViolation) {
    this.writable = writable;
    this.onQueueViolation = onQueueViolation;
    this.violated = false;
  }

  writeFrame(frame) {
    if (this.violated || this.writable.destroyed || !this.writable.writable) {
      return false;
    }
    const line = `${JSON.stringify(frame)}\n`;
    const byteLength = Buffer.byteLength(line, "utf8");
    if (byteLength > MAX_FRAME_BYTES) {
      this.violated = true;
      this.onQueueViolation("FRAME_LIMIT");
      return false;
    }
    const queued = typeof this.writable.writableLength === "number" ? this.writable.writableLength : 0;
    if (queued + byteLength > MAX_OUTBOUND_QUEUE_BYTES) {
      this.violated = true;
      this.onQueueViolation("QUEUE_LIMIT");
      return false;
    }
    try {
      this.writable.write(line, "utf8");
      return true;
    } catch {
      this.violated = true;
      return false;
    }
  }
}

export function attachBridgeConnection(readable, writable, options = {}) {
  const allowCommandOverride = Boolean(options.allowCommandOverride);
  const baseOverrides = { ...(options.agentOverrides ?? parseEnvAgentOverrides()) };
  const acpxModulePromise = options.acpxModule
    ? Promise.resolve(options.acpxModule)
    : loadAcpxRuntimeModule(options.runtimeModule);

  let started = false;
  let shuttingDown = false;
  let settledEmitted = false;
  let cancelRequested = false;
  let activeRuntime = null;
  let activeTurn = null;
  let activeAbort = null;
  let protocolViolation = null;
  let activeRequestId = null;

  const writer = new BoundedNdjsonWriter(writable, (violation) => {
    protocolViolation = protocolViolation ?? violation;
    if (activeAbort && !activeAbort.signal.aborted) {
      activeAbort.abort(violation);
    }
    if (activeTurn) {
      void activeTurn.cancel({ reason: violation }).catch(() => {});
    }
    if (typeof writable.destroy === "function" && writable !== process.stdout) {
      writable.destroy();
    }
  });

  function emitSettled(payload) {
    if (settledEmitted) {
      return;
    }
    settledEmitted = true;
    writer.writeFrame({
      type: "settled",
      requestId: payload.requestId ?? activeRequestId ?? "unknown",
      turnResult: payload.turnResult,
      assurance: payload.assurance,
      assistantText: payload.assistantText ?? "",
      assistantTextOverflow: Boolean(payload.assistantTextOverflow),
      toolAudit: payload.toolAudit ?? [],
      protocolViolation: payload.protocolViolation ?? protocolViolation ?? null,
    });
  }

  function unsentAssurance(requestId, durationMs) {
    return {
      schemaVersion: 1,
      identity: {
        requestId: requestId ?? "unknown",
        turnId: `pre-dispatch-${requestId ?? "unknown"}`,
      },
      delivery: "unsent",
      transport: "not_dispatched",
      turnStatus: "failed",
      backendOutcome: "unknown",
      businessValidation: "unknown",
      cancellation: {
        requested: cancelRequested,
        notificationWritten: false,
        acknowledged: false,
        nativeToolsStopped: "unknown",
      },
      cleanup: "not_started",
      failureCategory: "before_dispatch",
      durationMs: Math.max(0, durationMs),
    };
  }

  async function shutdownRuntime() {
    const runtime = activeRuntime;
    activeRuntime = null;
    if (runtime && typeof runtime.shutdown === "function") {
      try {
        await runtime.shutdown();
      } catch {
        // Best-effort runtime teardown; settlement preserves primary outcome.
      }
    }
  }

  async function handleStart(command) {
    const startedAt = performance.now();
    const requestId =
      typeof command.requestId === "string" && command.requestId.trim()
        ? command.requestId.trim()
        : null;
    activeRequestId = requestId;

    if (
      !requestId ||
      typeof command.agent !== "string" ||
      !command.agent.trim() ||
      typeof command.cwd !== "string" ||
      !command.cwd.trim() ||
      typeof command.prompt !== "string"
    ) {
      protocolViolation = "INVALID_START_COMMAND";
      emitSettled({
        requestId: requestId ?? "unknown",
        turnResult: {
          status: "failed",
          error: { message: "Invalid bridge start command", code: "INVALID_START_COMMAND" },
        },
        assurance: unsentAssurance(requestId, performance.now() - startedAt),
        protocolViolation,
      });
      return;
    }

    const allowedToolsList = Array.isArray(command.allowedTools)
      ? command.allowedTools.filter((name) => typeof name === "string" && name.trim().length > 0).map(canonicalToolName)
      : [];
    const allowedSet = new Set(allowedToolsList);
    const overrides = { ...baseOverrides };

    if (command.agentCommand !== undefined) {
      if (!allowCommandOverride) {
        protocolViolation = "DISALLOWED_AGENT_COMMAND_OVERRIDE";
        emitSettled({
          requestId,
          turnResult: {
            status: "failed",
            error: {
              message: "agentCommand override is disabled in locked container mode",
              code: protocolViolation,
            },
          },
          assurance: unsentAssurance(requestId, performance.now() - startedAt),
          protocolViolation,
        });
        return;
      }
      if (
        !Array.isArray(command.agentCommand) ||
        command.agentCommand.length === 0 ||
        !command.agentCommand.every((part) => typeof part === "string" && part.length > 0)
      ) {
        protocolViolation = "INVALID_AGENT_COMMAND";
        emitSettled({
          requestId,
          turnResult: {
            status: "failed",
            error: { message: "Invalid agentCommand array", code: protocolViolation },
          },
          assurance: unsentAssurance(requestId, performance.now() - startedAt),
          protocolViolation,
        });
        return;
      }
      overrides[command.agent.trim()] = [...command.agentCommand];
    }

    const toolAudit = [];
    const seenToolCalls = new Map();
    let segmentText = "";
    let activeMessageId = null;
    let assistantTextOverflow = false;

    try {
      const acpx = await acpxModulePromise;
      const mcpServers = allowedSet.size > 0 ? buildMcpServers(command.mcpServer) : [];
      const agentProcessEnv = sanitizeStringRecord(command.agentEnv);
      const maxMessageBytes =
        typeof command.maxMessageBytes === "number" &&
        Number.isInteger(command.maxMessageBytes) &&
        command.maxMessageBytes > 0 &&
        command.maxMessageBytes <= MAX_FRAME_BYTES
          ? command.maxMessageBytes
          : MAX_FRAME_BYTES;

      const runtime = acpx.createAcpRuntime({
        cwd: command.cwd,
        sessionStore: acpx.createMemorySessionStore(),
        agentRegistry: acpx.createAgentRegistry({
          allowPackageExecFallback: false,
          overrides,
        }),
        mcpServers,
        permissionMode: "deny-all",
        nonInteractivePermissions: "fail",
        onPermissionRequest: async () => ({ outcome: "reject_always" }),
        fs: false,
        terminal: false,
        agentProcessEnvAllow: [],
        agentProcessEnv,
        maxMessageBytes,
        // Plan B supplies a trusted outer group guard; preserve its group for every descendant.
        processGroupCleanup: options.processGroupCleanup !== false,
        timeoutMs:
          typeof command.timeoutMs === "number" && Number.isFinite(command.timeoutMs) && command.timeoutMs > 0
            ? Math.floor(command.timeoutMs)
            : undefined,
        observation: {
          sink: (observation) => {
            writer.writeFrame({ type: "observation", observation });
          },
        },
      });
      activeRuntime = runtime;

      const sessionOptions = {};
      if (typeof command.model === "string" && command.model.trim()) {
        sessionOptions.model = command.model.trim();
      }
      if (typeof command.systemPrompt === "string" && command.systemPrompt.trim()) {
        sessionOptions.systemPrompt = command.systemPrompt;
      }
      if (allowedToolsList.length > 0) {
        sessionOptions.allowedTools = [...allowedToolsList];
      }

      const sessionKey = `run-${requestId}`;
      const handle = await runtime.ensureSession({
        sessionKey,
        agent: command.agent.trim(),
        mode: "oneshot",
        cwd: command.cwd,
        sessionOptions: Object.keys(sessionOptions).length > 0 ? sessionOptions : undefined,
      });

      const capabilityEvidence =
        typeof runtime.getCapabilityEvidence === "function"
          ? await runtime.getCapabilityEvidence({ handle })
          : null;

      writer.writeFrame({
        type: "ready",
        requestId,
        sessionKey,
        backendSessionId: handle.backendSessionId ?? null,
        capabilityEvidence,
      });

      const abortController = new AbortController();
      activeAbort = abortController;
      if (cancelRequested) {
        abortController.abort("cancelled_before_start");
      }

      const turn = runtime.startTurn({
        handle,
        text: command.prompt,
        mode: "prompt",
        requestId,
        timeoutMs:
          typeof command.timeoutMs === "number" && Number.isFinite(command.timeoutMs) && command.timeoutMs > 0
            ? Math.floor(command.timeoutMs)
            : undefined,
        assurance: true,
        signal: abortController.signal,
      });
      activeTurn = turn;

      for await (const event of turn.events) {
        if (protocolViolation) {
          break;
        }
        if (event.type === "text_delta") {
          if (event.stream === "thought" || typeof event.text !== "string" || event.text.length === 0) {
            continue;
          }
          if (typeof event.messageId === "string" && event.messageId.length > 0) {
            if (activeMessageId !== null && activeMessageId !== event.messageId) {
              segmentText = "";
              assistantTextOverflow = false;
            }
            activeMessageId = event.messageId;
          }
          if (!assistantTextOverflow) {
            if (segmentText.length + event.text.length > MAX_ASSISTANT_TEXT_CHARS) {
              assistantTextOverflow = true;
              segmentText = "";
            } else {
              segmentText += event.text;
            }
          }
          for (let offset = 0; offset < event.text.length; offset += MAX_DELTA_CHUNK_CHARS) {
            const chunk = event.text.slice(offset, offset + MAX_DELTA_CHUNK_CHARS);
            if (!writer.writeFrame({ type: "delta", text: chunk })) {
              break;
            }
          }
          continue;
        }

        if (event.type === "tool_call") {
          // Rule 1: Multi-turn tool loop segmentation — reset authoritative assistant text on tool calls.
          segmentText = "";
          activeMessageId = null;
          assistantTextOverflow = false;

          const phase = event.tag === "tool_call_update" ? "update" : "call";
          const toolCallId = typeof event.toolCallId === "string" ? event.toolCallId : null;
          const rawTitle = typeof event.title === "string" && event.title.trim() ? event.title.trim() : null;
          const explicitName = rawTitle && rawTitle !== "tool call" ? rawTitle : null;
          let resolvedName;
          let allowed;

          if (phase === "update" && toolCallId && seenToolCalls.has(toolCallId)) {
            const priorName = seenToolCalls.get(toolCallId);
            if (explicitName === null || canonicalToolName(explicitName) === priorName) {
              resolvedName = priorName;
              allowed = allowedSet.has(resolvedName);
            } else {
              resolvedName = canonicalToolName(explicitName);
              allowed = false;
            }
          } else if (explicitName !== null) {
            resolvedName = canonicalToolName(explicitName);
            allowed = allowedSet.has(resolvedName);
            if (toolCallId && allowed) {
              seenToolCalls.set(toolCallId, resolvedName);
            }
          } else {
            resolvedName = "<unknown>";
            allowed = false;
          }

          const auditEntry = {
            toolCallId,
            name: resolvedName,
            phase,
            status: typeof event.status === "string" ? event.status : "unknown",
            allowed,
          };
          if (toolAudit.length < MAX_TOOL_AUDIT_ENTRIES) {
            toolAudit.push(auditEntry);
          }
          writer.writeFrame({ type: "tool_audit", ...auditEntry });

          // Rule 5: Dual-guard unauthorized tool interception.
          if (!allowed) {
            protocolViolation = "UNAUTHORIZED_TOOL_CALL";
            abortController.abort(protocolViolation);
            void turn.cancel({ reason: protocolViolation }).catch(() => {});
            break;
          }
        }
      }

      const turnResult = await turn.result;
      const assurance = turn.assurance ? await turn.assurance : null;
      await shutdownRuntime();

      emitSettled({
        requestId,
        turnResult,
        assurance,
        assistantText: protocolViolation || assistantTextOverflow ? "" : segmentText,
        assistantTextOverflow,
        toolAudit,
        protocolViolation,
      });
    } catch (error) {
      await shutdownRuntime();
      emitSettled({
        requestId,
        turnResult: {
          status: "failed",
          error: extractErrorFields(error),
        },
        assurance: unsentAssurance(requestId, performance.now() - startedAt),
        assistantText: "",
        assistantTextOverflow,
        toolAudit,
        protocolViolation,
      });
    } finally {
      activeTurn = null;
      activeAbort = null;
    }
  }

  function handleCommand(line) {
    if (shuttingDown) {
      return;
    }
    let command;
    try {
      command = JSON.parse(line);
    } catch {
      protocolViolation = "INVALID_JSON";
      emitSettled({
        requestId: activeRequestId ?? "unknown",
        turnResult: { status: "failed", error: { message: "Invalid JSON command", code: "INVALID_JSON" } },
        assurance: unsentAssurance(activeRequestId, 0),
        protocolViolation,
      });
      return;
    }
    if (!command || typeof command !== "object" || Array.isArray(command)) {
      protocolViolation = "UNEXPECTED_COMMAND";
      emitSettled({
        requestId: activeRequestId ?? "unknown",
        turnResult: { status: "failed", error: { message: "Command must be a JSON object", code: protocolViolation } },
        assurance: unsentAssurance(activeRequestId, 0),
        protocolViolation,
      });
      return;
    }

    if (command.type === "start") {
      if (started) {
        protocolViolation = "DUPLICATE_START";
        if (activeAbort && !activeAbort.signal.aborted) {
          activeAbort.abort(protocolViolation);
        }
        if (activeTurn) {
          void activeTurn.cancel({ reason: protocolViolation }).catch(() => {});
        }
        return;
      }
      started = true;
      void handleStart(command);
      return;
    }

    if (command.type === "cancel") {
      cancelRequested = true;
      const reason = typeof command.reason === "string" && command.reason.trim() ? command.reason.trim() : "cancelled";
      if (activeAbort && !activeAbort.signal.aborted) {
        activeAbort.abort(reason);
      }
      if (activeTurn) {
        void activeTurn.cancel({ reason }).catch(() => {});
      }
      return;
    }

    if (command.type === "shutdown") {
      shuttingDown = true;
      cancelRequested = true;
      if (activeAbort && !activeAbort.signal.aborted) {
        activeAbort.abort("shutdown");
      }
      const closeAll = async () => {
        if (activeTurn) {
          try {
            await activeTurn.cancel({ reason: "shutdown" });
          } catch {
            // ignore
          }
        }
        await shutdownRuntime();
        if (writable !== process.stdout && !writable.destroyed) {
          writable.end();
        }
        if (typeof options.onShutdown === "function") {
          options.onShutdown();
        }
      };
      void closeAll();
      return;
    }

    protocolViolation = "UNEXPECTED_COMMAND";
    if (activeAbort && !activeAbort.signal.aborted) {
      activeAbort.abort(protocolViolation);
    }
    if (activeTurn) {
      void activeTurn.cancel({ reason: protocolViolation }).catch(() => {});
    } else {
      emitSettled({
        requestId: activeRequestId ?? "unknown",
        turnResult: { status: "failed", error: { message: "Unexpected bridge command", code: protocolViolation } },
        assurance: unsentAssurance(activeRequestId, 0),
        protocolViolation,
      });
    }
  }

  const chunks = [];
  let bufferedBytes = 0;

  readable.on("data", (chunk) => {
    const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk, "utf8");
    let start = 0;
    while (start < buf.length) {
      const nl = buf.indexOf(0x0a, start);
      if (nl === -1) {
        const slice = buf.subarray(start);
        bufferedBytes += slice.length;
        if (bufferedBytes > MAX_FRAME_BYTES) {
          protocolViolation = "FRAME_LIMIT";
          chunks.length = 0;
          bufferedBytes = 0;
          emitSettled({
            requestId: activeRequestId ?? "unknown",
            turnResult: { status: "failed", error: { message: "Inbound bridge frame exceeds 1 MiB", code: "FRAME_LIMIT" } },
            assurance: unsentAssurance(activeRequestId, 0),
            protocolViolation,
          });
          if (typeof readable.destroy === "function" && readable !== process.stdin) {
            readable.destroy();
          }
          return;
        }
        chunks.push(slice);
        break;
      }
      const piece = buf.subarray(start, nl);
      if (bufferedBytes + piece.length > MAX_FRAME_BYTES) {
        protocolViolation = "FRAME_LIMIT";
        chunks.length = 0;
        bufferedBytes = 0;
        emitSettled({
          requestId: activeRequestId ?? "unknown",
          turnResult: { status: "failed", error: { message: "Inbound bridge frame exceeds 1 MiB", code: "FRAME_LIMIT" } },
          assurance: unsentAssurance(activeRequestId, 0),
          protocolViolation,
        });
        if (typeof readable.destroy === "function" && readable !== process.stdin) {
          readable.destroy();
        }
        return;
      }
      chunks.push(piece);
      const line = Buffer.concat(chunks).toString("utf8").replace(/\r$/, "");
      chunks.length = 0;
      bufferedBytes = 0;
      if (line.length > 0) {
        handleCommand(line);
      }
      start = nl + 1;
    }
  });

  readable.on("end", () => {
    if (chunks.length > 0 && !shuttingDown) {
      const line = Buffer.concat(chunks).toString("utf8").replace(/\r$/, "");
      chunks.length = 0;
      bufferedBytes = 0;
      if (line.length > 0) {
        handleCommand(line);
      }
    }
  });

  return {
    shutdown: async () => {
      shuttingDown = true;
      if (activeAbort && !activeAbort.signal.aborted) {
        activeAbort.abort("shutdown");
      }
      await shutdownRuntime();
    },
  };
}

export async function startBridgeSocketServer(socketPath, options = {}) {
  try {
    fs.unlinkSync(socketPath);
  } catch (error) {
    if (error && error.code !== "ENOENT") {
      throw error;
    }
  }
  const server = net.createServer((socket) => {
    attachBridgeConnection(socket, socket, options);
  });
  await new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(socketPath, () => {
      server.off("error", reject);
      resolve();
    });
  });
  fs.chmodSync(socketPath, 0o600);
  return server;
}

function parseCliArgs(argv) {
  const args = { stdio: false, socket: null, allowCommandOverride: false };
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === "--stdio") {
      args.stdio = true;
    } else if (arg === "--allow-command-override") {
      args.allowCommandOverride = true;
    } else if (arg === "--socket" && i + 1 < argv.length) {
      args.socket = argv[++i];
    } else {
      throw new Error(`Unsupported bridge argument: ${arg}`);
    }
  }
  if (!args.stdio && !args.socket) {
    args.stdio = true;
  }
  return args;
}

const isMain = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(new URL(import.meta.url).pathname);

if (isMain) {
  const cli = parseCliArgs(process.argv.slice(2));
  if (cli.socket) {
    const server = await startBridgeSocketServer(cli.socket, {
      allowCommandOverride: cli.allowCommandOverride,
    });
    const stop = () => {
      server.close(() => process.exit(0));
    };
    process.on("SIGTERM", stop);
    process.on("SIGINT", stop);
  } else {
    attachBridgeConnection(process.stdin, process.stdout, {
      allowCommandOverride: cli.allowCommandOverride,
      onShutdown: () => process.exit(0),
    });
  }
}
