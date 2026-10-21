import { test, expect } from "@playwright/test";
import http from "node:http";
import { readFile } from "node:fs/promises";
import { resolve, extname, sep } from "node:path";

// Exercise the built management UI with controlled API failures. Authentication,
// persistence and authorization are independently covered by the real server tests.
let server, origin;
test.beforeAll(async () => {
  const roots = [
    resolve("target/frontend-dist"),
    resolve("src/main/resources/static"),
  ];
  const types = {
    ".html": "text/html",
    ".js": "text/javascript",
    ".css": "text/css",
    ".json": "application/json",
    ".svg": "image/svg+xml",
    ".png": "image/png",
    ".woff2": "font/woff2",
    ".txt": "text/plain",
  };
  server = http.createServer(async (request, response) => {
    const pathname = new URL(request.url, "http://localhost").pathname;
    const path =
      pathname === "/" || pathname === "/admin" || pathname === "/admin/"
        ? "index.html"
        : decodeURIComponent(pathname).replace(/^\/+/, "");
    for (const root of roots) {
      const filename = resolve(root, path);
      if (!filename.startsWith(root + sep)) continue;
      try {
        const body = await readFile(filename);
        response.writeHead(200, {
          "Content-Type":
            types[extname(filename)] || "application/octet-stream",
          "Cache-Control": "no-store",
        });
        response.end(body);
        return;
      } catch {}
    }
    response.writeHead(404);
    response.end("Not found");
  });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  origin = `http://127.0.0.1:${server.address().port}`;
});
test.afterAll(async () => {
  if (server) {
    server.closeAllConnections();
    await new Promise((resolve) => server.close(resolve));
  }
});

async function fixture(page, { enabled = true, disabled = false } = {}) {
  const errors = [];
  page.on("pageerror", (error) => errors.push(error.message));
  const base = {
    id: "default",
    revision: 1,
    name: "团队技术助手",
    systemPrompt: "回答前先核实资料，避免编造。",
    enabled: true,
    contextMaxCharacters: 16000,
    historyTurns: 5,
    ragTopK: 4,
    maxInputTokens: 8000,
    maxOutputTokens: 2000,
    maxRunTokens: 12000,
    allowedTools: ["search_knowledge"],
    maxToolCalls: 8,
    maxToolRetries: 2,
    updatedAt: Date.now(),
  };
  const state = {
    logged: false,
    conflict: false,
    expire: false,
    blocked: false,
    disabled,
    loginDelay: 0,
    loginError: "",
    writes: [],
    errors,
    agents: [
      base,
      { ...base, id: "research", name: "资料研究助手", enabled: false },
    ],
    policy: {
      revision: 0,
      permissions: null,
      allowedAgents: null,
      updated_at: 0,
    },
    quota: { maxActiveRuns: 10, dailyTokens: 100000, monthlyTokens: 3000000 },
  };
  await page.route("**/api/admin/console/**", async (route) => {
    const request = route.request(),
      path = new URL(request.url()).pathname.replace("/api/admin/console", ""),
      method = request.method();
    const json = (value, status = 200) =>
      route.fulfill({ status, json: value });
    if (state.disabled) return json({ error: "not_found" }, 404);
    const session = {
      authenticated: true,
      csrfToken: "fixture-csrf",
      expiresAt: Date.now() + 3600000,
      authenticationEnabled: enabled,
    };
    if (path === "/session")
      return state.logged
        ? json(session)
        : json({ error: "unauthorized" }, 401);
    if (path === "/login") {
      if (state.loginError) return json({ error: state.loginError }, 403);
      if (request.postDataJSON().key !== "fixture-bootstrap-key")
        return json({ error: "unauthorized" }, 401);
      if (state.loginDelay)
        await new Promise((resolve) => setTimeout(resolve, state.loginDelay));
      state.logged = true;
      return json(session);
    }
    if (!state.logged) return json({ error: "unauthorized" }, 401);
    if (method !== "GET") {
      state.writes.push({
        path,
        method,
        csrf: request.headers()["x-csrf-token"],
        body: request.postData() ? request.postDataJSON() : undefined,
      });
      if (request.headers()["x-csrf-token"] !== "fixture-csrf")
        return json({ error: "csrf_required" }, 403);
    }
    if (path === "/overview")
      return json({
        authenticationEnabled: enabled,
        provider: {
          mode: "fake",
          chatModel: "fixture-model",
          asrModel: "",
          ttsModel: "",
          ttsEnabled: false,
          apiKeyConfigured: false,
        },
        deploymentTools: {
          enabled: true,
          allowWrites: false,
          allowed: ["search_knowledge", "read_file"],
        },
        counts: { tenants: 3, users: 12, sessions: 47, activeRuns: 2 },
        permissions: [
          {
            id: "run:create",
            label: "创建任务",
            description: "允许发送消息并执行任务",
          },
          {
            id: "tools:read",
            label: "读取工具",
            description: "允许调用读取型工具",
          },
        ],
      });
    if (path === "/agents" && method === "GET")
      return json({ items: state.agents });
    if (path === "/agents" && method === "POST") {
      const input = request.postDataJSON();
      if (state.agents.some((agent) => agent.id === input.id))
        return json({ error: "agent_exists" }, 409);
      const created = { ...input, revision: 1, updatedAt: Date.now() };
      state.agents.push(created);
      return json(created);
    }
    if (path.startsWith("/agents/")) {
      const id = decodeURIComponent(path.split("/")[2]),
        agent = state.agents.find((value) => value.id === id);
      if (!agent) return json({ error: "not_found" }, 404);
      if (method === "GET") return json(agent);
      if (state.conflict) return json({ error: "configuration_conflict" }, 409);
      Object.assign(agent, {
        ...request.postDataJSON(),
        revision: agent.revision + 1,
        updatedAt: Date.now(),
      });
      return json(agent);
    }
    if (path === "/tenants")
      return json({
        items: [
          {
            tenantId: "engineering",
            userCount: 8,
            sessionCount: 31,
            activeRuns: 1,
            blocked: false,
            ...state.quota,
          },
        ],
        offset: 0,
        limit: 50,
        hasMore: false,
      });
    if (path === "/tenants/engineering/users")
      return json({
        items: [
          {
            userId: "alice",
            displayName: "Alice",
            sessionCount: 4,
            activeRuns: 0,
            blocked: state.blocked,
            policy: state.policy,
            observedPermissions: ["run:create", "tools:read"],
          },
        ],
        offset: 0,
        limit: 50,
        hasMore: false,
      });
    if (path === "/tenants/engineering/users/alice/permissions") {
      if (method === "PUT")
        state.policy = {
          ...request.postDataJSON(),
          revision: state.policy.revision + 1,
          updated_at: Date.now(),
        };
      return json(state.policy);
    }
    if (path === "/tenants/engineering/users/alice/blocked") {
      state.blocked = request.postDataJSON().blocked;
      return json({ blocked: state.blocked });
    }
    if (path === "/tenants/engineering/quota") {
      if (method === "PUT") state.quota = request.postDataJSON();
      return json(state.quota);
    }
    if (path === "/audit") {
      if (state.expire) {
        state.logged = false;
        return json({ error: "expired" }, 401);
      }
      return json({
        items: [
          {
            auditId: "a1",
            actorId: "bootstrap-admin",
            tenantId: "engineering",
            userId: "alice",
            action: "user_permissions_updated",
            details: {
              revision: 2,
              note: '<img src=x onerror="window.__adminXss=true">',
              permissions: ["run:create"],
            },
            createdAt: Date.now(),
          },
        ],
        offset: 0,
        limit: 50,
        hasMore: false,
      });
    }
    if (path === "/logout") {
      state.logged = false;
      return route.fulfill({ status: 204 });
    }
    return json({ error: "unhandled_fixture_route" }, 404);
  });
  return state;
}
async function login(page) {
  await page.goto(origin + "/admin/");
  await page.locator("#admin-login-key").fill("fixture-bootstrap-key");
  await page.locator("#admin-login-submit").click();
  await expect(page.locator("#admin-agent-save")).toBeVisible();
}
async function selectUser(page) {
  await page.locator("#admin-nav-users").click();
  await page.getByRole("button", { name: /engineering/ }).click();
  await page.getByRole("button", { name: /Alice/ }).click();
  await expect(page.locator("#admin-user-save")).toBeVisible();
}

test("management login clears the bootstrap key, keeps it out of browser storage and logs out", async ({
  page,
}) => {
  const state = await fixture(page);
  state.loginDelay = 150;
  await page.goto(origin + "/admin/");
  await page.locator("#admin-login-key").fill("fixture-bootstrap-key");
  await page.locator("#admin-login-submit").click();
  await expect(page.locator("#admin-login-key")).toHaveValue("");
  await expect(page.locator("#admin-agent-save")).toBeVisible();
  const storage = await page.evaluate(() =>
    JSON.stringify({
      local: { ...localStorage },
      session: { ...sessionStorage },
    }),
  );
  expect(storage).not.toContain("fixture-bootstrap-key");
  expect(storage).not.toContain("fixture-csrf");
  await page.locator("#admin-logout").click();
  await expect(page.locator("#admin-login-key")).toBeVisible();
  await expect(page.locator(".admin-overview")).toHaveCount(0);
  expect(state.writes.at(-1)).toMatchObject({
    path: "/logout",
    csrf: "fixture-csrf",
  });
  expect(state.errors).toEqual([]);
});

test("transport restrictions explain HTTPS instead of misreporting a correct key", async ({
  page,
}) => {
  const state = await fixture(page);
  state.loginError = "secure_admin_transport_required";
  await page.goto(origin + "/admin/");
  await page.locator("#admin-login-key").fill("fixture-bootstrap-key");
  await page.locator("#admin-login-submit").click();
  await expect(page.getByText(/管理后台要求 HTTPS 连接/)).toBeVisible();
  await expect(page.getByText(/管理密钥不正确/)).toHaveCount(0);
  await expect(page.locator("#admin-login-key")).toHaveValue("");
});

test("the disabled console explains deployment setup without exposing a login form", async ({
  page,
}) => {
  await fixture(page, { disabled: true });
  await page.goto(origin + "/admin/");
  await expect(page.getByText(/管理后台尚未启用/)).toBeVisible();
  await expect(page.locator("#admin-login-key")).toHaveCount(0);
  await expect(
    page.getByRole("link", { name: "返回对话", exact: true }),
  ).toHaveAttribute("href", "/");
});

test("agents can be created and independently configured without changing other agents", async ({
  page,
}) => {
  const state = await fixture(page);
  await login(page);
  await page.locator("#admin-new-agent").click();
  await page.locator("input[name=id]").fill("default");
  await page.locator("input[name=name]").fill("支持助手");
  await page.locator("textarea[name=systemPrompt]").fill("只回答支持流程。");
  await page.locator("#admin-agent-save").click();
  await expect(page.getByText(/这个 Agent ID 已存在/)).toBeVisible();
  await expect(page.locator("textarea[name=systemPrompt]")).toHaveValue(
    "只回答支持流程。",
  );
  await page.locator("input[name=id]").fill("support");
  await page.locator("#admin-agent-save").click();
  await expect(
    page.getByText("Agent「支持助手」已创建。", { exact: true }),
  ).toBeVisible();
  expect(state.agents).toHaveLength(3);
  await expect(page.locator("input[name=id]")).toBeDisabled();
  await page.locator("input[name=name]").fill("支持专员");
  await page.locator("input[name=enabled]").uncheck();
  await page.locator("#admin-agent-save").click();
  await expect(
    page.getByText("Agent 配置已保存。", { exact: true }),
  ).toBeVisible();
  expect(state.agents.find((agent) => agent.id === "support")).toMatchObject({
    name: "支持专员",
    enabled: false,
    systemPrompt: "只回答支持流程。",
  });
  expect(state.agents[0].name).toBe("团队技术助手");
  await page.locator("[data-admin-agent-id=default]").click();
  await expect(page.locator("input[name=name]")).toHaveValue("团队技术助手");
  expect(state.writes.every((write) => write.csrf === "fixture-csrf")).toBe(
    true,
  );
  expect(state.errors).toEqual([]);
});

test("a revision conflict preserves edits until the administrator explicitly reloads", async ({
  page,
}) => {
  const state = await fixture(page);
  await login(page);
  state.conflict = true;
  await page.locator("input[name=name]").fill("保留我尚未保存的修改");
  await page.locator("#admin-agent-save").click();
  await expect(page.getByText(/配置已被其他管理员修改/)).toBeVisible();
  await expect(page.locator("input[name=name]")).toHaveValue(
    "保留我尚未保存的修改",
  );
  page.once("dialog", (dialog) => dialog.accept());
  await page.getByRole("button", { name: "重新加载配置", exact: true }).click();
  await expect(page.locator("input[name=name]")).toHaveValue("团队技术助手");
  expect(state.agents[0].name).toBe("团队技术助手");
});

test("user policy combines scope limits with selected agents and confirms user disable", async ({
  page,
}) => {
  const state = await fixture(page);
  await login(page);
  await selectUser(page);
  await expect(page.getByText(/有效权限是身份令牌/)).toBeVisible();
  await page.locator('input[name=permissions][value="tools:read"]').uncheck();
  await page.locator("input[name=allAgents]").uncheck();
  await page.locator("input[name=allowedAgents][value=research]").check();
  await page.locator("#admin-user-save").click();
  await expect(page.getByText(/用户权限已保存/)).toBeVisible();
  expect(state.policy.permissions).toEqual(["run:create"]);
  expect(state.policy.allowedAgents).toEqual(["research"]);
  await page.getByRole("button", { name: "禁用用户", exact: true }).click();
  expect(state.blocked).toBe(false);
  await page.getByRole("button", { name: "确认禁用", exact: true }).click();
  await expect(page.getByText("用户已禁用。", { exact: true })).toBeVisible();
  expect(state.blocked).toBe(true);
  await page.getByRole("button", { name: "恢复用户", exact: true }).click();
  await expect(page.getByText("用户已恢复。", { exact: true })).toBeVisible();
  expect(state.blocked).toBe(false);
});

test("anonymous deployments keep user and quota writes disabled while agent configuration works", async ({
  page,
}) => {
  const state = await fixture(page, { enabled: false });
  await login(page);
  await expect(page.locator("#admin-agent-save")).toBeEnabled();
  await selectUser(page);
  await expect(page.getByText(/当前部署未启用用户身份认证/)).toBeVisible();
  await expect(page.locator("#admin-user-save")).toBeDisabled();
  await expect(
    page.getByRole("button", { name: "禁用用户", exact: true }),
  ).toBeDisabled();
  await page.locator("#admin-nav-quota").click();
  await page.getByRole("button", { name: /engineering/ }).click();
  await expect(page.locator("#admin-quota-save")).toBeDisabled();
  expect(state.writes).toHaveLength(0);
});

test("tenant budgets validate monthly against daily limits before saving", async ({
  page,
}) => {
  const state = await fixture(page);
  await login(page);
  await page.locator("#admin-nav-quota").click();
  await page.getByRole("button", { name: /engineering/ }).click();
  await page.locator("input[name=maxActiveRuns]").fill("4");
  await page.locator("input[name=monthlyTokens]").fill("1");
  await page.locator("#admin-quota-save").click();
  expect(state.writes).toHaveLength(0);
  await page.locator("input[name=monthlyTokens]").fill("3000000");
  await page.locator("#admin-quota-save").click();
  await expect(
    page.getByText("租户配额已保存。", { exact: true }),
  ).toBeVisible();
  expect(state.quota.maxActiveRuns).toBe(4);
});

test("audit values remain text on mobile and an expired session clears privileged content", async ({
  page,
}) => {
  const state = await fixture(page);
  await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  await page.locator("#admin-nav-audit").click();
  await expect(page.getByText("更新用户权限", { exact: true })).toBeVisible();
  await page.getByText("查看变更详情", { exact: true }).click();
  await expect(page.locator(".admin-audit-body pre")).toContainText(
    "<img src=x",
  );
  expect(await page.evaluate(() => window.__adminXss)).toBeUndefined();
  expect(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= window.innerWidth + 1,
    ),
  ).toBe(true);
  await expect(page.locator("#admin-nav-users")).toBeVisible();
  state.expire = true;
  await page.getByRole("button", { name: "刷新审计记录" }).click();
  await expect(page.locator("#admin-login-key")).toBeVisible();
  await expect(page.locator(".admin-overview,.admin-audit-entry")).toHaveCount(
    0,
  );
  await expect(page.locator("#admin-login-key")).toHaveValue("");
  expect(state.errors).toEqual([]);
});
