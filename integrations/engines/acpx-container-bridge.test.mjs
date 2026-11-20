import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import fs from "node:fs/promises";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import { startBridgeSocketServer } from "./acpx-container-bridge.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const BRIDGE_PATH = path.join(HERE, "acpx-container-bridge.mjs");
const MOCK_PEER_PATH = path.join(HERE, "acp-mock-peer.mjs");
const ACPX_RUNTIME_PATH = process.env.ACPX_RUNTIME_MODULE || "/Volumes/data/acpx/dist/runtime.js";

function runStdioBridge(commands, extraArgs = ["--stdio", "--allow-command-override"]) {
  return new Promise((resolve, reject) => {
    const child = spawn(process.execPath, [BRIDGE_PATH, ...extraArgs], {
      env: {
        ...process.env,
        ACPX_RUNTIME_MODULE: ACPX_RUNTIME_PATH,
      },
      stdio: ["pipe", "pipe", "pipe"],
    });
    const frames = [];
    let stderr = "";
    let stdoutBuf = "";

    child.stderr.on("data", (chunk) => {
      stderr += chunk.toString("utf8");
    });

    child.stdout.on("data", (chunk) => {
      stdoutBuf += chunk.toString("utf8");
      while (true) {
        const idx = stdoutBuf.indexOf("\n");
        if (idx === -1) {
          break;
        }
        const line = stdoutBuf.slice(0, idx).trim();
        stdoutBuf = stdoutBuf.slice(idx + 1);
        if (line) {
          const parsed = JSON.parse(line);
          frames.push(parsed);
          if (parsed.type === "settled") {
            child.stdin.write(`${JSON.stringify({ type: "shutdown" })}\n`);
          }
        }
      }
    });

    child.once("error", reject);
    child.once("close", (code) => {
      resolve({ code, frames, stderr });
    });

    for (const cmd of commands) {
      if (typeof cmd === "string") {
        child.stdin.write(cmd);
      } else {
        child.stdin.write(`${JSON.stringify(cmd)}\n`);
      }
    }
  });
}

test("acpx-container-bridge completes normal turn with assurance and excludes thought chunks", async (t) => {
  const cwd = await fs.mkdtemp(path.join(os.tmpdir(), "sa-bridge-normal-"));
  t.after(() => fs.rm(cwd, { recursive: true, force: true }));

  const { code, frames, stderr } = await runStdioBridge([
    {
      type: "start",
      requestId: "req-normal-1",
      agent: "fixture",
      agentCommand: [process.execPath, MOCK_PEER_PATH],
      cwd,
      prompt: "thought:hello",
      allowedTools: [],
    },
  ]);

  assert.equal(code, 0, stderr);
  const ready = frames.find((f) => f.type === "ready");
  const deltas = frames.filter((f) => f.type === "delta").map((f) => f.text).join("");
  const observations = frames.filter((f) => f.type === "observation");
  const settled = frames.find((f) => f.type === "settled");

  assert.ok(ready);
  assert.equal(ready.requestId, "req-normal-1");
  assert.equal(deltas, "PUBLIC_ANSWER");
  assert.ok(!deltas.includes("HIDDEN_REASONING"));
  assert.ok(observations.length >= 1);
  assert.ok(settled);
  assert.equal(settled.protocolViolation, null);
  assert.equal(settled.assistantText, "PUBLIC_ANSWER");
  assert.equal(settled.turnResult.status, "completed");
  assert.equal(settled.turnResult.stopReason, "end_turn");
  assert.equal(settled.assurance.delivery, "finished");
  assert.equal(settled.assurance.transport, "response");
  assert.equal(settled.assurance.failureCategory, "none");
  assert.equal(settled.assurance.cleanup, "owned_close_settled");
});

test("acpx-container-bridge resets authoritative segmentText after tool_call and on messageId switch", async (t) => {
  const cwd = await fs.mkdtemp(path.join(os.tmpdir(), "sa-bridge-seg-"));
  t.after(() => fs.rm(cwd, { recursive: true, force: true }));

  const toolRun = await runStdioBridge([
    {
      type: "start",
      requestId: "req-tool-seg",
      agent: "fixture",
      agentCommand: [process.execPath, MOCK_PEER_PATH],
      cwd,
      prompt: "pretext: tool:mcp__streamagent__resource_read",
      allowedTools: ["resource_read"],
    },
  ]);
  assert.equal(toolRun.code, 0, toolRun.stderr);
  const settledTool = toolRun.frames.find((f) => f.type === "settled");
  assert.equal(settledTool.protocolViolation, null);
  assert.equal(settledTool.assistantText, "POST_TOOL_FINAL");
  assert.equal(settledTool.toolAudit.length, 2);
  assert.equal(settledTool.toolAudit[0].name, "resource_read");
  assert.equal(settledTool.toolAudit[0].allowed, true);
  assert.equal(settledTool.toolAudit[1].phase, "update");
  assert.equal(settledTool.toolAudit[1].allowed, true);

  const msgSwitchRun = await runStdioBridge([
    {
      type: "start",
      requestId: "req-msg-switch",
      agent: "fixture",
      agentCommand: [process.execPath, MOCK_PEER_PATH],
      cwd,
      prompt: "msgswitch:",
      allowedTools: [],
    },
  ]);
  assert.equal(msgSwitchRun.code, 0, msgSwitchRun.stderr);
  const settledSwitch = msgSwitchRun.frames.find((f) => f.type === "settled");
  assert.equal(settledSwitch.assistantText, "SECOND_SEGMENT");
});

test("acpx-container-bridge fails closed on unauthorized tool_call (Rule 5 dual-guard)", async (t) => {
  const cwd = await fs.mkdtemp(path.join(os.tmpdir(), "sa-bridge-unauth-"));
  t.after(() => fs.rm(cwd, { recursive: true, force: true }));

  const { code, frames, stderr } = await runStdioBridge([
    {
      type: "start",
      requestId: "req-unauth",
      agent: "fixture",
      agentCommand: [process.execPath, MOCK_PEER_PATH],
      cwd,
      prompt: "tool:bash",
      allowedTools: ["resource_read"],
    },
  ]);

  assert.equal(code, 0, stderr);
  const settled = frames.find((f) => f.type === "settled");
  assert.ok(settled);
  assert.equal(settled.protocolViolation, "UNAUTHORIZED_TOOL_CALL");
  assert.equal(settled.assistantText, "");
  assert.equal(settled.toolAudit[0].name, "bash");
  assert.equal(settled.toolAudit[0].allowed, false);
});

test("acpx-container-bridge rejects agentCommand override when locked down and rejects offline fallback agents", async (t) => {
  const cwd = await fs.mkdtemp(path.join(os.tmpdir(), "sa-bridge-lock-"));
  t.after(() => fs.rm(cwd, { recursive: true, force: true }));

  const locked = await runStdioBridge(
    [
      {
        type: "start",
        requestId: "req-locked",
        agent: "fixture",
        agentCommand: [process.execPath, MOCK_PEER_PATH],
        cwd,
        prompt: "hi",
        allowedTools: [],
      },
    ],
    ["--stdio"],
  );
  assert.equal(locked.code, 0, locked.stderr);
  const settledLocked = locked.frames.find((f) => f.type === "settled");
  assert.equal(settledLocked.protocolViolation, "DISALLOWED_AGENT_COMMAND_OVERRIDE");
  assert.equal(settledLocked.assurance.delivery, "unsent");
  assert.equal(settledLocked.assurance.transport, "not_dispatched");

  // mux is package-exec-only in acpx: allowPackageExecFallback: false must fail before dispatch!
  const offline = await runStdioBridge([
    {
      type: "start",
      requestId: "req-offline",
      agent: "mux",
      cwd,
      prompt: "hi",
      allowedTools: [],
    },
  ]);
  assert.equal(offline.code, 0, offline.stderr);
  const settledOffline = offline.frames.find((f) => f.type === "settled");
  assert.equal(settledOffline.turnResult.status, "failed");
  assert.equal(settledOffline.assurance.delivery, "unsent");
  assert.equal(settledOffline.assurance.transport, "not_dispatched");
});

test("acpx-container-bridge enforces maxMessageBytes and supports Unix socket transport", async (t) => {
  const cwd = await fs.mkdtemp(path.join(os.tmpdir(), "sa-bridge-sock-"));
  const sockPath = path.join(cwd, "bridge.sock");
  t.after(() => fs.rm(cwd, { recursive: true, force: true }));

  const oversized = await runStdioBridge([
    {
      type: "start",
      requestId: "req-oversized",
      agent: "fixture",
      agentCommand: [process.execPath, MOCK_PEER_PATH],
      cwd,
      prompt: "oversized:",
      allowedTools: [],
      maxMessageBytes: 512,
    },
  ]);
  const settledOversized = oversized.frames.find((f) => f.type === "settled");
  assert.equal(settledOversized.turnResult.status, "failed");

  const server = await startBridgeSocketServer(sockPath, {
    allowCommandOverride: true,
    runtimeModule: ACPX_RUNTIME_PATH,
  });
  t.after(() => new Promise((r) => server.close(() => r())));

  const socketFrames = await new Promise((resolve, reject) => {
    const client = net.createConnection(sockPath);
    const collected = [];
    let buf = "";
    client.on("error", reject);
    client.on("connect", () => {
      client.write(
        `${JSON.stringify({
          type: "start",
          requestId: "req-sock-1",
          agent: "fixture",
          agentCommand: [process.execPath, MOCK_PEER_PATH],
          cwd,
          prompt: "via-socket",
          allowedTools: [],
        })}\n`,
      );
    });
    client.on("data", (chunk) => {
      buf += chunk.toString("utf8");
      while (true) {
        const idx = buf.indexOf("\n");
        if (idx === -1) break;
        const line = buf.slice(0, idx).trim();
        buf = buf.slice(idx + 1);
        if (line) {
          const parsed = JSON.parse(line);
          collected.push(parsed);
          if (parsed.type === "settled") {
            client.write(`${JSON.stringify({ type: "shutdown" })}\n`);
          }
        }
      }
    });
    client.on("close", () => resolve(collected));
  });

  const settledSock = socketFrames.find((f) => f.type === "settled");
  assert.ok(settledSock);
  assert.equal(settledSock.assistantText, "ok:via-socket");
  assert.equal(settledSock.assurance.delivery, "finished");
});

test("acpx-container-bridge handles cancel command cleanly", async (t) => {
  const cwd = await fs.mkdtemp(path.join(os.tmpdir(), "sa-bridge-cancel-"));
  t.after(() => fs.rm(cwd, { recursive: true, force: true }));

  const frames = await new Promise((resolve, reject) => {
    const child = spawn(process.execPath, [BRIDGE_PATH, "--stdio", "--allow-command-override"], {
      env: { ...process.env, ACPX_RUNTIME_MODULE: ACPX_RUNTIME_PATH },
      stdio: ["pipe", "pipe", "pipe"],
    });
    const collected = [];
    let buf = "";
    child.stdout.on("data", (chunk) => {
      buf += chunk.toString("utf8");
      while (true) {
        const idx = buf.indexOf("\n");
        if (idx === -1) break;
        const line = buf.slice(0, idx).trim();
        buf = buf.slice(idx + 1);
        if (line) {
          const parsed = JSON.parse(line);
          collected.push(parsed);
          if (parsed.type === "ready") {
            setTimeout(() => {
              child.stdin.write(`${JSON.stringify({ type: "cancel", reason: "user_cancelled" })}\n`);
            }, 50);
          }
          if (parsed.type === "settled") {
            child.stdin.write(`${JSON.stringify({ type: "shutdown" })}\n`);
          }
        }
      }
    });
    child.once("error", reject);
    child.once("close", () => resolve(collected));
    child.stdin.write(
      `${JSON.stringify({
        type: "start",
        requestId: "req-cancel",
        agent: "fixture",
        agentCommand: [process.execPath, MOCK_PEER_PATH],
        cwd,
        prompt: "slow:wait",
        allowedTools: [],
      })}\n`,
    );
  });

  const settled = frames.find((f) => f.type === "settled");
  assert.ok(settled);
  assert.equal(settled.assurance.cancellation.requested, true);
  assert.notEqual(settled.turnResult.status, "completed");
});
