import {selectAgent} from "./browser-controls.js";
import { test, expect } from "@playwright/test";
import { spawn } from "node:child_process";
import { mkdtempSync, openSync, closeSync, existsSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { once } from "node:events";
import { createHmac } from "node:crypto";
import http from "node:http";
import net from "node:net";

const java = process.env.JAVA_HOME
  ? join(process.env.JAVA_HOME, "bin/java")
  : existsSync("/opt/homebrew/opt/openjdk@21/bin/java")
    ? "/opt/homebrew/opt/openjdk@21/bin/java"
    : "java";
const adminKey = "agents-browser-bootstrap-key-at-least-32-bytes";
const secret = "agents-browser-jwt-secret-at-least-32-bytes";
let upstream, anonymous, authenticated;
const processes = [];
const inputs = [];
async function unusedPort() {
  const socket = net.createServer();
  await new Promise((resolve) => socket.listen(0, "127.0.0.1", resolve));
  const port = socket.address().port;
  await new Promise((resolve) => socket.close(resolve));
  return port;
}
function token(user, scope = "runs:read runs:execute") {
  const header = Buffer.from(
    JSON.stringify({ alg: "HS256", typ: "JWT" }),
  ).toString("base64url");
  const claims = Buffer.from(
    JSON.stringify({
      iss: "agents-browser",
      aud: "stream-agent",
      sub: user,
      tenant_id: "tenant-agents",
      scope,
      display_name: user,
      exp: Math.floor(Date.now() / 1000) + 300,
    }),
  ).toString("base64url");
  return `${header}.${claims}.${createHmac("sha256", secret).update(`${header}.${claims}`).digest("base64url")}`;
}
async function startServer(auth) {
  const directory = mkdtempSync(join(tmpdir(), "stream-agent-agents-")),
    port = await unusedPort(),
    origin = `http://127.0.0.1:${port}`;
  const fd = openSync(join(directory, "server.log"), "a");
  const processHandle = spawn(
    java,
    [
      "-jar",
      (process.env.AGENT_TEST_JAR || "target/stream-agent-0.1.0-SNAPSHOT.jar"),
      `--server.port=${port}`,
      "--agent.grpc.port=0",
      "--agent.models.mode=compatible",
      `--agent.models.base-url=http://127.0.0.1:${upstream.address().port}/v1`,
      "--agent.models.chat-model=agents-fixture",
      "--agent.models.tts-enabled=false",
      "--agent.kafka.enabled=false",
      "--agent.redis.enabled=false",
      "--agent.admin.console-enabled=true",
      `--agent.admin.key=${adminKey}`,
      "--agent.admin.cookie-secure=false",
      `--agent.admin.public-origin=${origin}`,
      `--agent.auth.enabled=${auth}`,
      `--agent.auth.jwt-secret=${secret}`,
      "--agent.auth.issuer=agents-browser",
      "--agent.auth.audience=stream-agent",
      `--spring.datasource.url=jdbc:h2:file:${join(directory, "database")};MODE=MySQL;WRITE_DELAY=0;MAX_COMPACT_TIME=60000;DB_CLOSE_ON_EXIT=FALSE`,
    ],
    { stdio: ["ignore", fd, fd] },
  );
  closeSync(fd);
  const server = { origin, processHandle, directory };
  processes.push(server);
  await expect
    .poll(
      async () => {
        try {
          return (await fetch(origin + "/api/config")).status;
        } catch {
          return 0;
        }
      },
      { timeout: 25000 },
    )
    .toBe(200);
  const login = await fetch(origin + "/api/admin/console/login", {
    method: "POST",
    headers: { Origin: origin, "Content-Type": "application/json" },
    body: JSON.stringify({ key: adminKey }),
  });
  expect(
    login.status,
    `management login failed; see ${directory}/server.log`,
  ).toBe(200);
  const session = await login.json(),
    cookie = login.headers.get("set-cookie").split(";")[0];
  server.admin = async (path, { method = "GET", body } = {}) => {
    const response = await fetch(origin + "/api/admin/console" + path, {
      method,
      headers: {
        Origin: origin,
        Cookie: cookie,
        "X-CSRF-Token": session.csrfToken,
        ...(body ? { "Content-Type": "application/json" } : {}),
      },
      ...(body ? { body: JSON.stringify(body) } : {}),
    });
    expect(
      response.status,
      `management ${method} ${path}`,
    ).toBeGreaterThanOrEqual(200);
    expect(response.status, `management ${method} ${path}`).toBeLessThan(300);
    return response.status === 204 ? undefined : response.json();
  };
  const defaults = await server.admin("/agents/default");
  await server.admin("/agents", {
    method: "POST",
    body: {
      ...defaults,
      id: "alpha",
      name: "Alpha 研究助手",
      revision: 0,
      updatedAt: 0,
      systemPrompt: "PRIVATE_ALPHA_INSTRUCTION: answer ALPHA_REPLY.",
      tools: [],
    },
  });
  await server.admin("/agents", {
    method: "POST",
    body: {
      ...defaults,
      id: "beta",
      name: "Beta 支持助手",
      revision: 0,
      updatedAt: 0,
      systemPrompt: "PRIVATE_BETA_INSTRUCTION: answer BETA_REPLY.",
      tools: [],
    },
  });
  if(auth) {
    const routing=await server.admin("/chat-routing");
    await server.admin("/chat-routing",{method:"PUT",body:{...routing,policy:{...routing.policy,defaultTarget:{id:"alpha",version:"current"}}}});
  }
  return server;
}
async function updateAgent(server, id, changes) {
  const current = await server.admin("/agents/" + id);
  return server.admin("/agents/" + id, {
    method: "PUT",
    body: { ...current, ...changes },
  });
}
async function userPolicy(user, permissions, allowedAgents) {
  const path = `/tenants/tenant-agents/users/${user}/permissions`,
    current = await authenticated.admin(path);
  return authenticated.admin(path, {
    method: "PUT",
    body: { revision: current.revision, permissions, allowedAgents },
  });
}
async function stored(page) {
  const actualName =
    new URL(page.url()).origin === authenticated.origin
      ? "stream-agent-account-" +
        (await page
          .locator("[data-account-key]")
          .getAttribute("data-account-key"))
      : "stream-agent-v2";
  return page.evaluate(
    (dbName) =>
      new Promise((resolve, reject) => {
        const request = indexedDB.open(dbName, 2);
        request.onerror = () => reject(request.error);
        request.onsuccess = () => {
          const db = request.result,
            tx = db.transaction("state"),
            read = tx.objectStore("state").get("session");
          let value;
          read.onsuccess = () => (value = read.result);
          tx.oncomplete = () => {
            db.close();
            resolve(value);
          };
          tx.onabort = () => {
            db.close();
            reject(tx.error);
          };
        };
      }),
    actualName,
  );
}
async function submit(page, text) {
  await page.locator("#text").fill(text);
  await page.locator("#send").click();
}
async function complete(page, reply) {
  await expect(page.locator("[data-run-id]").last()).toHaveAttribute(
    "data-run-status",
    "COMPLETED",
  );
  await expect(page.locator("#log")).toContainText(reply);
}
async function newConversation(page, agent) {
  const previous = (await stored(page)).credentials.session_id;
  await selectAgent(page,agent);
  await page.locator("#new-conversation").click();
  await expect
    .poll(async () => (await stored(page)).credentials.session_id)
    .not.toBe(previous);
  await expect(page.locator("#status")).toContainText("已连接");
  return (await stored(page)).credentials;
}
async function authenticate(page, user, scope) {
  await page.goto(authenticated.origin);
  await expect(page.locator("#identity-login")).toBeVisible();
  const jwt = token(user, scope);
  await page.locator("#identity-token").fill(jwt);
  await page.locator("#identity-login button[type=submit]").click();
  await expect(page.locator("#status")).toContainText("已连接");
  return jwt;
}

test.beforeAll(async () => {
  upstream = http.createServer((request, response) => {
    let body = "";
    request.on("data", (chunk) => (body += chunk));
    request.on("end", () => {
      const input = JSON.parse(body),
        system = input.messages
          .filter((message) => message.role === "system")
          .map((message) => message.content)
          .join("\n");
      inputs.push(input);
      const output = system.includes("PRIVATE_ALPHA_INSTRUCTION")
        ? "ALPHA_REPLY"
        : system.includes("PRIVATE_BETA_INSTRUCTION")
          ? "BETA_REPLY"
          : "DEFAULT_REPLY";
      response.writeHead(200, { "Content-Type": "text/event-stream" });
      response.end(
        "data: " +
          JSON.stringify({ choices: [{ delta: { content: output } }] }) +
          "\n\ndata: [DONE]\n\n",
      );
    });
  });
  await new Promise((resolve) => upstream.listen(0, "127.0.0.1", resolve));
  anonymous = await startServer(false);
  authenticated = await startServer(true);
});
test.afterAll(async () => {
  for (const server of processes) {
    if (server.processHandle.exitCode === null) {
      const exited = once(server.processHandle, "exit");
      server.processHandle.kill("SIGTERM");
      await exited;
    }
  }
  if (upstream) {
    upstream.closeAllConnections();
    await new Promise((resolve) => upstream.close(resolve));
  }
});

test("the real admin page logs in and edits an independently stored agent", async ({
  page,
}) => {
  await page.goto(anonymous.origin + "/admin/");
  await page.locator("#admin-login-key").fill(adminKey);
  await page.locator("#admin-login-submit").click();
  await page.getByRole('tab',{name:"角色设定",exact:true}).click();
  await expect(page.locator("#admin-agent-save")).toBeVisible();
  await page.locator("[data-admin-agent-id=beta]").click();
  await expect(page.locator("input[name=name]")).toHaveValue("Beta 支持助手");
  await page.locator("input[name=name]").fill("Beta 支持工作台");
  await page.locator("#admin-agent-save").click();
  await expect(
    page.getByText("Agent 配置已保存。", { exact: true }),
  ).toBeVisible();
  expect((await anonymous.admin("/agents/beta")).name).toBe("Beta 支持工作台");
  expect((await anonymous.admin("/agents/alpha")).name).toBe("Alpha 研究助手");
  await page.reload();
  await expect(page.locator("#admin-agent-save")).toBeVisible();
  await expect(page.locator("#admin-login-key")).toHaveCount(0);
  await page.locator("#admin-logout").click();
  await expect(page.locator("#admin-login-key")).toBeVisible();
});

test("new conversation selection binds agents while history and refresh preserve each binding", async ({
  page,
}) => {
  await page.goto(anonymous.origin);
  await expect(page.locator("#status")).toContainText("已连接");
  await expect(
    page.locator("#new-conversation-agent option[value=alpha]"),
  ).toHaveCount(1);
  const alpha = await newConversation(page, "alpha");
  expect(alpha.agent_id).toBe("alpha");
  await submit(page, "alpha 会话的任务");
  await complete(page, "ALPHA_REPLY");
  const beta = await newConversation(page, "beta");
  expect(beta.agent_id).toBe("beta");
  await submit(page, "beta 会话的任务");
  await complete(page, "BETA_REPLY");
  await page
    .locator(`button[data-conversation-id="${alpha.session_id}"]`)
    .click();
  await expect(page.locator("#status")).toContainText("已连接");
  await expect(page.locator("#log")).toContainText("ALPHA_REPLY");
  await expect(page.locator("#log")).not.toContainText("BETA_REPLY");
  await selectAgent(page,"beta");
  expect((await stored(page)).credentials.agent_id).toBe("alpha");
  await page.reload();
  await expect(page.locator("#status")).toContainText("已连接");
  expect((await stored(page)).credentials).toEqual(alpha);
  await expect(page.locator("#log")).toContainText("ALPHA_REPLY");
  const catalog = await page.evaluate(async (credentials) => {
    const response = await fetch(
      `/api/sessions/${credentials.session_id}/agents`,
      {
        headers: {
          Authorization: "Bearer " + credentials.resume_token,
          "X-Client-Stream": credentials.client_stream_id,
        },
      },
    );
    return { status: response.status, body: await response.json() };
  }, alpha);
  expect(catalog.status).toBe(200);
  expect(catalog.body.items.map((item) => item.id)).toEqual(
    expect.arrayContaining(["default", "alpha", "beta"]),
  );
  expect(
    catalog.body.items.every(
      (item) =>
        JSON.stringify(Object.keys(item).sort()) ===
        JSON.stringify(["id", "name"]),
    ),
  ).toBe(true);
  expect(JSON.stringify(catalog)).not.toContain("PRIVATE_ALPHA_INSTRUCTION");
  expect(JSON.stringify(catalog)).not.toContain("systemPrompt");
});

test("pausing an agent rejects pending input without losing its identity and supports safe retry", async ({
  page,
}) => {
  const commands = [];
  await page.routeWebSocket("**/ws", (route) => {
    const server = route.connectToServer();
    route.onMessage((message) => {
      if (typeof message === "string") {
        const value = JSON.parse(message);
        if (value.command_id) commands.push(value);
      }
      server.send(message);
    });
  });
  await page.goto(anonymous.origin);
  await expect(page.locator("#status")).toContainText("已连接");
  const beta = await newConversation(page, "beta");
  await updateAgent(anonymous, "beta", { enabled: false });
  try {
    await submit(page, "暂停后保留的输入");
    await expect(page.locator("#rejected-command")).toBeVisible();
    await expect(page.locator("#rejection-message")).toContainText(
      /暂停|未启用/,
    );
    const rejected = (await stored(page)).pending[0];
    expect((await stored(page)).rejection.code).toBe("agent_disabled");
    await expect(page.locator("[data-run-id]")).toHaveCount(0);
    expect((await stored(page)).credentials).toEqual(beta);
    await updateAgent(anonymous, "beta", { enabled: true });
    await page.locator("#retry-pending").click();
    await complete(page, "BETA_REPLY");
    await expect(page.locator("#pending")).toContainText("本地未确认命令 0");
    expect(
      commands
        .filter((command) => command.type === "text.submit")
        .map((command) => [command.command_id, command.client_seq]),
    ).toEqual([
      [rejected.command_id, 1],
      [rejected.command_id, 1],
    ]);
    await expect(page.locator("[data-run-id]")).toHaveCount(1);
  } finally {
    await updateAgent(anonymous, "beta", { enabled: true });
  }
});

test("an authenticated user whose default agent is forbidden starts with an allowed agent", async ({
  page,
}) => {
  await userPolicy("alpha-user", ["runs:read", "runs:execute"], ["alpha"]);
  const jwt = await authenticate(page, "alpha-user");
  const state = await stored(page);
  expect(state.credentials.agent_id).toBe("alpha");
  await expect(
    page.locator('#new-conversation-agent option:not([value=""])'),
  ).toHaveCount(1);
  await expect(
    page.locator('#new-conversation-agent option:not([value=""])'),
  ).toHaveAttribute("value", "alpha");
  await submit(page, "仅允许 alpha 的任务");
  await complete(page, "ALPHA_REPLY");
  expect(JSON.stringify(await stored(page))).not.toContain(jwt);
  const denied = await fetch(authenticated.origin + "/api/sessions", {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      Authorization: "Bearer " + jwt,
    },
    body: JSON.stringify({
      client_stream_id: crypto.randomUUID(),
      agent_id: "beta",
    }),
  });
  expect(denied.status).toBe(403);
});

test("admin permissions never grant scopes absent from a user JWT and login refresh retries the same command", async ({
  page,
}) => {
  await userPolicy("jwt-limited", ["runs:read", "runs:execute"], ["alpha"]);
  await authenticate(page, "jwt-limited", "runs:read");
  await submit(page, "没有执行scope也不能被后台提权");
  await expect(page.locator("#rejected-command")).toBeVisible();
  const pending = (await stored(page)).pending[0];
  await expect(page.locator("[data-run-id]")).toHaveCount(0);
  await page.locator("#refresh-identity").click();
  await page
    .locator("#identity-token")
    .fill(token("jwt-limited", "runs:read runs:execute"));
  await page.locator("#identity-login button[type=submit]").click();
  await complete(page, "ALPHA_REPLY");
  await expect(page.locator("#pending")).toContainText("本地未确认命令 0");
  expect((await stored(page)).next_seq).toBe(pending.client_seq + 1);
});
