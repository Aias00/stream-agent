#!/usr/bin/env node
/**
 * Self-contained ACP v1 test peer fixture used by bridge and Java E2E tests.
 * Never used in production deployments.
 */

import readline from "node:readline";

let mcpServers = [];
let pendingCancel = null;

function send(msg) {
  process.stdout.write(`${JSON.stringify(msg)}\n`);
}

function notifyUpdate(sessionId, update) {
  send({
    jsonrpc: "2.0",
    method: "session/update",
    params: { sessionId, update },
  });
}

async function callProxyIfRequested(prompt) {
  if (!prompt.includes("proxy:")) {
    return null;
  }
  const openaiBase = process.env.OPENAI_BASE_URL;
  const openaiKey = process.env.OPENAI_API_KEY;
  const anthropicBase = process.env.ANTHROPIC_BASE_URL;
  const anthropicKey = process.env.ANTHROPIC_API_KEY;
  const geminiBase = process.env.GEMINI_BASE_URL;
  const geminiKey = process.env.GEMINI_API_KEY;
  const model = process.env.STREAMAGENT_MODEL || "gpt-4o-mini";

  let url;
  let headers;
  let body;

  if (prompt.includes("proxy:anthropic") && anthropicBase && anthropicKey) {
    url = `${anthropicBase.replace(/\/+$/, "")}/messages`;
    headers = {
      "Content-Type": "application/json",
      "x-api-key": anthropicKey,
      "anthropic-version": "2023-06-01",
    };
    body = {
      model,
      max_tokens: 128,
      stream: true,
      messages: [{ role: "user", content: prompt }],
    };
  } else if (prompt.includes("proxy:gemini") && geminiBase && geminiKey) {
    url = `${geminiBase.replace(/\/+$/, "")}/models/${encodeURIComponent(model)}:streamGenerateContent?alt=sse`;
    headers = {
      "Content-Type": "application/json",
      "x-goog-api-key": geminiKey,
    };
    body = {
      contents: [{ role: "user", parts: [{ text: prompt }] }],
    };
  } else if (prompt.includes("proxy:responses") && openaiBase && openaiKey) {
    url = `${openaiBase.replace(/\/+$/, "")}/responses`;
    headers = {
      "Content-Type": "application/json",
      Authorization: `Bearer ${openaiKey}`,
    };
    body = {
      model,
      stream: true,
      input: prompt,
    };
  } else if (openaiBase && openaiKey) {
    url = `${openaiBase.replace(/\/+$/, "")}/chat/completions`;
    headers = {
      "Content-Type": "application/json",
      Authorization: `Bearer ${openaiKey}`,
    };
    body = {
      model,
      stream: true,
      messages: [{ role: "user", content: prompt }],
    };
  } else {
    throw new Error("Missing proxy env vars for proxy: fixture command");
  }

  const response = await fetch(url, {
    method: "POST",
    headers,
    body: JSON.stringify(body),
  });
  const text = await response.text();
  return { status: response.status, text };
}

async function callMcpToolIfConfigured(toolName, args) {
  const server = mcpServers.find((entry) => entry && entry.type === "http" && typeof entry.url === "string");
  if (!server) {
    return null;
  }
  const headers = { "Content-Type": "application/json" };
  if (Array.isArray(server.headers)) {
    for (const pair of server.headers) {
      if (pair && typeof pair.name === "string" && typeof pair.value === "string") {
        headers[pair.name] = pair.value;
      }
    }
  }
  const res = await fetch(server.url, {
    method: "POST",
    headers,
    body: JSON.stringify({
      jsonrpc: "2.0",
      id: 1,
      method: "tools/call",
      params: { name: toolName, arguments: args },
    }),
  });
  return res.json();
}

async function handlePrompt(id, params) {
  const sessionId = params?.sessionId || "sess-fixture-1";
  const blocks = Array.isArray(params?.prompt) ? params.prompt : [];
  const prompt = blocks
    .filter((b) => b && b.type === "text" && typeof b.text === "string")
    .map((b) => b.text)
    .join("\n");

  if (prompt.includes("slow:")) {
    await new Promise((resolve) => {
      pendingCancel = resolve;
      setTimeout(resolve, 10_000).unref();
    });
    pendingCancel = null;
    send({ jsonrpc: "2.0", id, result: { stopReason: "cancelled" } });
    return;
  }

  if (prompt.includes("oversized:")) {
    notifyUpdate(sessionId, {
      sessionUpdate: "agent_message_chunk",
      content: { type: "text", text: "A".repeat(2048) },
    });
    send({ jsonrpc: "2.0", id, result: { stopReason: "end_turn" } });
    return;
  }

  if (prompt.includes("thought:")) {
    notifyUpdate(sessionId, {
      sessionUpdate: "agent_thought_chunk",
      content: { type: "text", text: "HIDDEN_REASONING" },
    });
  }

  if (prompt.includes("pretext:")) {
    notifyUpdate(sessionId, {
      sessionUpdate: "agent_message_chunk",
      content: { type: "text", text: "PRE_TOOL_PROSE " },
    });
  }

  const toolMatch = prompt.match(/tool:([A-Za-z0-9_.:-]+)/);
  let mcpOutput = "";
  if (toolMatch) {
    const toolName = toolMatch[1];
    notifyUpdate(sessionId, {
      sessionUpdate: "tool_call",
      toolCallId: "tc-1",
      title: toolName,
      status: "in_progress",
    });
    if (prompt.includes("call_mcp")) {
      const canonical = toolName.startsWith("mcp__streamagent__")
        ? toolName.slice("mcp__streamagent__".length)
        : toolName;
      const mcpResp = await callMcpToolIfConfigured(canonical, { path: "README.md" });
      const text = mcpResp?.result?.content?.[0]?.text;
      if (typeof text === "string") {
        mcpOutput = text;
      }
    }
    notifyUpdate(sessionId, {
      sessionUpdate: "tool_call_update",
      toolCallId: "tc-1",
      status: "completed",
    });
  }

  if (prompt.includes("proxy:")) {
    await callProxyIfRequested(prompt);
  }

  if (prompt.includes("msgswitch:")) {
    notifyUpdate(sessionId, {
      sessionUpdate: "agent_message_chunk",
      messageId: "msg-1",
      content: { type: "text", text: "FIRST_SEGMENT" },
    });
    notifyUpdate(sessionId, {
      sessionUpdate: "agent_message_chunk",
      messageId: "msg-2",
      content: { type: "text", text: "SECOND_SEGMENT" },
    });
  } else {
    const finalText = mcpOutput
      ? `POST_TOOL_FINAL:${mcpOutput}`
      : prompt.includes("pretext:")
        ? "POST_TOOL_FINAL"
        : prompt.includes("thought:")
          ? "PUBLIC_ANSWER"
          : `ok:${prompt}`;
    notifyUpdate(sessionId, {
      sessionUpdate: "agent_message_chunk",
      content: { type: "text", text: finalText },
    });
  }

  const stopReason = prompt.includes("stop:max_tokens") ? "max_tokens" : "end_turn";
  send({ jsonrpc: "2.0", id, result: { stopReason } });
}

const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
rl.on("line", (line) => {
  const trimmed = line.trim();
  if (!trimmed) {
    return;
  }
  let msg;
  try {
    msg = JSON.parse(trimmed);
  } catch {
    return;
  }
  if (msg.method === "initialize") {
    send({
      jsonrpc: "2.0",
      id: msg.id,
      result: {
        protocolVersion: 1,
        agentCapabilities: { loadSession: false },
      },
    });
    return;
  }
  if (msg.method === "session/new") {
    mcpServers = Array.isArray(msg.params?.mcpServers) ? msg.params.mcpServers : [];
    const modelId = process.env.STREAMAGENT_MODEL || "gpt-4o-mini";
    send({
      jsonrpc: "2.0",
      id: msg.id,
      result: {
        sessionId: "sess-fixture-1",
        models: {
          currentModelId: modelId,
          availableModels: [{ modelId, name: modelId }],
        },
      },
    });
    return;
  }
  if (msg.method === "session/set_model" || msg.method === "session/set_config_option") {
    send({ jsonrpc: "2.0", id: msg.id, result: {} });
    return;
  }
  if (msg.method === "session/cancel") {
    if (pendingCancel) {
      pendingCancel();
    }
    return;
  }
  if (msg.method === "session/prompt") {
    void handlePrompt(msg.id, msg.params).catch((err) => {
      send({
        jsonrpc: "2.0",
        id: msg.id,
        error: { code: -32000, message: String(err?.message || err) },
      });
    });
  }
});
