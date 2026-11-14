import {adminNavigate, openAdminSettings} from "./browser-controls.js";
import { test, expect } from "@playwright/test";
import http from "node:http";
import { readFile } from "node:fs/promises";
import { resolve, extname, sep } from "node:path";

// Exercise the built management UI with controlled API failures. Authentication,
// persistence and authorization are independently covered by the real server tests.
let server, origin;
test.beforeAll(async () => {
  const roots = [
    resolve(process.env.ADMIN_WEB_DIST || "target/frontend-dist"),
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
    resources: { maxConnections: 256, maxRunningRuns: 4 },
    organization: { tenantId: "engineering", revision: 0, name: "engineering", managed: false, enabled: true, updatedAt: 0 },
    roles: [],
    members: {},
    accounts: [],
    accountConflict: false,
    organizationConflict: false,
    libraries: [],
    sharedDocuments: {},
    knowledgeConflict: false,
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
    if ((path === "/session" || path === "/session/status"))
      return state.logged
        ? json(session)
        : path === "/session/status" ? json({authenticated:false}) : json({ error: "unauthorized" }, 401);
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
    if (path === "/tools" && method === "GET") return json({items:[{name:"read_file",version:"1",executor:"MODEL",effect:"READ",available:true},{name:"search_knowledge",version:"1",executor:"MODEL",effect:"READ",available:true}]});
    if (path === "/agents/validate" && method === "POST") {
      const draft=request.postDataJSON();return json({agentId:draft.id,revision:draft.revision,processorCount:0,processorPlanSha256:null});
    }
    if (path === "/agent-presets" && method === "GET") return json({items:[],source:"fixture"});
    if (path === "/agents" && method === "GET")
      return json({ items: state.agents });
    if (path === "/agents" && method === "POST") {
      const input = request.postDataJSON();
      if (state.agents.some((agent) => agent.id === input.id))
        return json({ error: "agent_exists" }, 409);
      const created = { ...input, name: input.name?.trim() || input.id, revision: 1, updatedAt: Date.now() };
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
    if (path === "/tenants/engineering/resources") {
      if (method === "PUT") state.resources = request.postDataJSON();
      return json(state.resources);
    }
    if (path === "/tenants/engineering/organization") {
      if (method === "PUT") {
        if (state.organizationConflict || request.postDataJSON().revision !== state.organization.revision) return json({ error: "revision_conflict" },409);
        state.organization = { ...request.postDataJSON(), revision: state.organization.revision + 1, updatedAt: Date.now() };
      }
      return json(state.organization);
    }
    if (path === "/tenants/engineering/knowledge") return json({items:state.libraries});
    if (path.startsWith("/tenants/engineering/knowledge/")) {
      const parts=path.split("/"), id=decodeURIComponent(parts[4]), library=state.libraries.find(item=>item.id===id);
      if(parts[5]==="documents") {
        if(method==="GET")return json({items:state.sharedDocuments[id]||[]});
        const revision=method==="DELETE"?Number(new URL(request.url()).searchParams.get("revision")):request.postDataJSON().revision;
        if(state.knowledgeConflict||revision!==library?.revision)return json({error:"revision_conflict"},409);
        if(method==="POST") {
          const body=request.postDataJSON(), doc={document_id:`doc-${Date.now()}`,title:body.title,source:body.source,created_at:Date.now()};
          state.sharedDocuments[id]=[...(state.sharedDocuments[id]||[]),doc];library.revision++;return json(doc,201);
        }
        state.sharedDocuments[id]=(state.sharedDocuments[id]||[]).filter(item=>item.document_id!==parts[6]);library.revision++;return json({deleted:true});
      }
      const body=request.postDataJSON();
      if(state.knowledgeConflict||body.revision!==(library?.revision||0))return json({error:"revision_conflict"},409);
      const saved={...body,revision:body.revision+1,updatedAt:Date.now()};state.libraries=[...state.libraries.filter(item=>item.id!==id),saved];return json(saved);
    }
    if (path === "/tenants/engineering/roles") return json({ items: state.roles });
    if (path === "/tenants/engineering/accounts") {
      if (method === "POST") {
        const body=request.postDataJSON();
        if(state.accounts.some(a=>a.loginName===body.loginName.toLowerCase()))return json({error:"revision_conflict"},409);
        const account={userId:`account:${state.accounts.length+1}`,loginName:body.loginName.toLowerCase(),displayName:body.displayName,enabled:true,hasPassword:Boolean(body.password),passwordChangeRequired:Boolean(body.password),revision:1,updatedAt:Date.now()};
        state.accounts.push(account);return json(account,201);
      }
      return json({items:state.accounts,hasMore:false,nextCursor:""});
    }
    if (path.startsWith("/tenants/engineering/accounts/")) {
      const user=decodeURIComponent(path.split("/")[4]),account=state.accounts.find(a=>a.userId===user),body=request.postDataJSON();
      if(!account)return json({error:"not_found"},404);
      if(state.accountConflict || body.revision!==account.revision)return json({error:"revision_conflict"},409);
      if(path.endsWith("/password"))Object.assign(account,{hasPassword:true,passwordChangeRequired:true});
      else Object.assign(account,{displayName:body.displayName,enabled:body.enabled});
      account.revision++;return json(account);
    }
    if (path.startsWith("/tenants/engineering/roles/")) {
      const body=request.postDataJSON(), old=state.roles.find(role=>role.id===body.id);
      if ((old?.revision || 0) !== body.revision) return json({ error: "revision_conflict" },409);
      const saved={ ...body, revision: body.revision+1, updatedAt: Date.now() };
      state.roles=[...state.roles.filter(role=>role.id!==saved.id),saved];return json(saved);
    }
    if (path === "/tenants/engineering/members") {
      const url=new URL(request.url()), after=url.searchParams.get("after") || "", limit=Number(url.searchParams.get("limit") || 50);
      const ids=Object.keys(state.members).sort().filter(id=>id>after), page=ids.slice(0,limit);
      return json({ items:page.map(id=>state.members[id]), hasMore:ids.length>limit, nextCursor:ids.length>limit?page.at(-1):"" });
    }
    if (path.startsWith("/tenants/engineering/members/")) {
      const user=decodeURIComponent(path.split("/").at(-1));
      if (method === "PUT") {
        const body=request.postDataJSON();
        if ((state.members[user]?.revision || 0) !== body.revision) return json({ error: "revision_conflict" },409);
        state.members[user]={ ...body, revision:body.revision+1, updatedAt:Date.now() };
      }
      return json(state.members[user] || { userId:user, revision:0, displayName:user, enabled:false, roleIds:[], updatedAt:0 });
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
  await page.getByRole('tab',{name:"角色设定",exact:true}).click();
  await expect(page.locator("#admin-agent-save")).toBeVisible();
  await openAdminSettings(page);
}
async function chooseTenant(page) {
  await expect(page.locator(".admin-tenant-current,.admin-tenant-chips").first()).toBeVisible();
  const choice=page.getByRole("button",{name:/engineering/});if(await choice.count())await choice.click();
}
async function selectUser(page) {
  await adminNavigate(page,"#admin-nav-users");
  await chooseTenant(page);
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
  await page.getByRole('tab',{name:"角色设定",exact:true}).click();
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
  await adminNavigate(page,"#admin-nav-quota");
  await chooseTenant(page);
  await expect(page.locator("#admin-quota-save")).toBeDisabled();
  await expect(page.locator("#admin-resources-save")).toBeDisabled();
  expect(state.writes).toHaveLength(0);
});

test("tenant budgets validate monthly against daily limits before saving", async ({
  page,
}) => {
  const state = await fixture(page);
  await login(page);
  await adminNavigate(page,"#admin-nav-quota");
  await chooseTenant(page);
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

test("tenant connection and execution limits validate and save independently from token budgets", async ({ page }) => {
  const state = await fixture(page);
  await login(page);
  await adminNavigate(page,"#admin-nav-quota");
  await chooseTenant(page);
  await page.locator("input[name=maxConnections]").fill("0");
  await page.locator("#admin-resources-save").click();
  expect(state.writes).toHaveLength(0);
  await page.locator("input[name=maxConnections]").fill("1000");
  await page.locator("input[name=maxRunningRuns]").fill("8");
  await page.locator("#admin-resources-save").click();
  await expect(page.getByText("租户资源上限已保存。", { exact: true })).toBeVisible();
  expect(state.resources).toEqual({ maxConnections: 1000, maxRunningRuns: 8 });
  expect(state.quota.maxActiveRuns).toBe(10);
  expect(state.errors).toEqual([]);
});

test("organization roles and provisioned members persist before enabling membership checks", async ({ page }) => {
  const state=await fixture(page);await login(page);
  await adminNavigate(page,"#admin-nav-organization");await chooseTenant(page);
  await page.locator("input[name=organizationName]").fill("工程团队");await page.locator("#admin-organization-save").click();
  await expect(page.getByText("组织策略已保存。", { exact:true })).toBeVisible();expect(state.organization.managed).toBe(false);
  await page.locator("input[name=roleId]").fill("writer");await page.locator("input[name=roleName]").fill("工程编辑者");
  await page.getByRole("checkbox", { name:"角色权限 run:create", exact:true }).check();
  await page.getByRole("checkbox", { name:"角色 Agent default", exact:true }).check();await page.locator("#admin-role-save").click();
  await expect(page.getByText("组织角色已保存。", { exact:true })).toBeVisible();
  await page.locator("input[name=roleName]").fill("未保存的角色名称");
  await expect(page.getByText("组织角色已保存。", { exact:true })).toHaveCount(0);
  await page.locator("input[name=memberLookup]").fill("alice@example.test");await page.getByRole("button", { name:"加载或新增成员", exact:true }).click();
  await page.locator("input[name=memberDisplayName]").fill("Alice <img src=x>");await page.locator("input[name=memberEnabled]").check();
  await page.getByRole("checkbox", { name:"成员角色 writer", exact:true }).check();await page.locator("#admin-member-save").click();
  await expect(page.getByText("组织成员已保存。", { exact:true })).toBeVisible();expect(state.members["alice@example.test"].roleIds).toEqual(["writer"]);
  await page.locator("input[name=organizationManaged]").check();
  await expect(page.getByText("组织策略已保存。", { exact:true })).toHaveCount(0);
  await page.locator("#admin-organization-save").click();
  await expect.poll(()=>state.organization.managed).toBe(true);
  expect(state.roles[0].permissions).toEqual(["run:create"]);expect(state.roles[0].allowedAgents).toEqual(["default"]);
  expect(state.roles[0].name).toBe("工程编辑者");await expect(page.locator("input[name=roleName]")).toHaveValue("未保存的角色名称");
  expect(state.writes.every(write=>write.csrf==="fixture-csrf")).toBe(true);
  await page.reload();await openAdminSettings(page);await adminNavigate(page,"#admin-nav-organization");await chooseTenant(page);
  await expect(page.locator("input[name=organizationManaged]")).toBeChecked();await expect(page.getByText("Alice <img src=x> · alice@example.test", { exact:true })).toBeVisible();
  expect(await page.locator("img[src=x]").count()).toBe(0);expect(state.errors).toEqual([]);
});

test("organization conflicts preserve the draft until explicit reload", async ({ page }) => {
  const state=await fixture(page);await login(page);await adminNavigate(page,"#admin-nav-organization");await chooseTenant(page);
  state.organizationConflict=true;await page.locator("input[name=organizationName]").fill("未提交的组织名称");await page.locator("#admin-organization-save").click();
  await expect(page.getByRole("alert")).toContainText("配置已被其他管理员修改");await expect(page.locator("input[name=organizationName]")).toHaveValue("未提交的组织名称");
  state.organizationConflict=false;state.organization={ ...state.organization,revision:1,name:"其他管理员的组织名称" };
  await page.getByRole("button", { name:"重新加载组织", exact:true }).click();await expect(page.locator("input[name=organizationName]")).toHaveValue("其他管理员的组织名称");
  expect(state.errors).toEqual([]);
});

test("organization and member writes remain disabled without user authentication", async ({ page }) => {
  const state=await fixture(page,{ enabled:false });state.organization.revision=1;
  state.roles=[{ id:"reader",revision:1,name:"Reader",enabled:true,permissions:[],allowedAgents:[],updatedAt:0 }];
  await login(page);await adminNavigate(page,"#admin-nav-organization");await chooseTenant(page);
  await expect(page.locator("#admin-organization-save")).toBeDisabled();await expect(page.locator("#admin-role-save")).toBeDisabled();
  await page.locator("input[name=memberLookup]").fill("alice");await page.getByRole("button", { name:"加载或新增成员", exact:true }).click();
  await expect(page.locator("#admin-member-save")).toBeDisabled();expect(state.writes).toHaveLength(0);expect(state.errors).toEqual([]);
});

test("audit cursor navigation supports back, refresh and tenant filter reset",async({page})=>{
  await fixture(page);const seen=[];
  await page.route(/\/api\/admin\/console\/audit\?/,route=>{
    const url=new URL(route.request().url());const cursor=url.searchParams.get("cursor");seen.push({cursor,tenant:url.searchParams.get("tenant")});
    return route.fulfill({json:{items:[{auditId:cursor?"older":"first",actorId:"operator",tenantId:"engineering",userId:cursor?"older-user":"first-user",action:"user_permissions_updated",details:{},createdAt:100}],limit:50,offset:0,hasMore:!cursor,nextCursor:cursor?"":"fixture-next"}});
  });
  await login(page);await adminNavigate(page,"#admin-nav-audit");
  await expect(page.locator(".admin-audit-entry")).toContainText("first-user");
  await page.getByRole("button",{name:"下一页",exact:true}).click();
  await expect(page.locator(".admin-audit-entry")).toContainText("older-user");
  await expect(page.getByRole("button",{name:"下一页",exact:true})).toBeDisabled();
  await page.getByRole("button",{name:"上一页",exact:true}).click();
  await expect(page.locator(".admin-audit-entry")).toContainText("first-user");
  await page.getByRole("button",{name:"下一页",exact:true}).click();
  await expect(page.locator(".admin-audit-entry")).toContainText("older-user");
  await page.getByRole("button",{name:"刷新审计记录"}).click();
  await expect(page.locator(".admin-audit-entry")).toContainText("first-user");
  await page.locator('input[name="auditTenant"]').fill("other-tenant");await page.getByRole("button",{name:"筛选",exact:true}).click();
  await expect.poll(()=>seen.at(-1)).toEqual({cursor:"",tenant:"other-tenant"});
});

test("audit values remain text on mobile and an expired session clears privileged content", async ({
  page,
}) => {
  const state = await fixture(page);
  await page.setViewportSize({ width: 390, height: 844 });
  await login(page);
  await adminNavigate(page,"#admin-nav-audit");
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
  await openAdminSettings(page);
  await expect(page.locator("#admin-nav-users")).toBeVisible();
  await page.keyboard.press("Escape");
  state.expire = true;
  await page.getByRole("button", { name: "刷新审计记录" }).click();
  await expect(page.locator("#admin-login-key")).toBeVisible();
  await expect(page.locator(".admin-overview,.admin-audit-entry")).toHaveCount(
    0,
  );
  await expect(page.locator("#admin-login-key")).toHaveValue("");
  expect(state.errors).toEqual([]);
});

test("login account management clears passwords and preserves conflicting profile drafts",async({page})=>{
  const state=await fixture(page);state.organization.revision=1;state.organization.managed=true;
  state.roles=[{id:"member",revision:1,name:"Member",enabled:true,permissions:[],allowedAgents:[],updatedAt:0}];
  await login(page);await adminNavigate(page,"#admin-nav-accounts");await chooseTenant(page);
  await page.locator("input[name=accountLoginName]").fill("Alice");await page.locator("input[name=accountDisplayName]").fill("Alice <img src=x>");
  await page.getByRole("checkbox",{name:"账号角色 member",exact:true}).check();
  const secret="initial admin account password 123";await page.locator("input[name=accountPassword]").fill(secret);await page.locator("input[name=accountPasswordConfirm]").fill(secret);
  await page.locator("#admin-account-save").click();await expect(page.getByText("登录账号已保存。",{exact:true})).toBeVisible();
  await expect(page.locator("input[name=accountPassword]")).toHaveValue("");await expect(page.locator("input[name=accountPasswordConfirm]")).toHaveValue("");
  expect(state.writes.find(w=>w.path.endsWith("/accounts")).body.roleIds).toEqual(["member"]);
  state.accountConflict=true;await page.locator("input[name=accountDisplayName]").fill("conflicting account draft");await page.locator("#admin-account-save").click();
  await expect(page.getByRole("alert")).toContainText("配置已被其他管理员修改");await expect(page.locator("input[name=accountDisplayName]")).toHaveValue("conflicting account draft");
  state.accountConflict=false;await page.getByRole("button",{name:"重新加载账号",exact:true}).click();await page.getByRole("button",{name:/Alice <img src=x> · alice/}).click();
  await page.locator("input[name=accountEnabled]").uncheck();await page.locator("#admin-account-save").click();await expect.poll(()=>state.accounts[0].enabled).toBe(false);
  await expect(page.locator("input[name=accountPassword]")).toBeVisible();await page.locator("input[name=accountPassword]").fill(secret);await page.locator("input[name=accountPasswordConfirm]").fill(secret);
  await page.locator("#admin-account-reset").click();await expect(page.getByText("密码已重置，旧登录已撤销；用户下次登录须修改密码。",{exact:true})).toBeVisible();
  await expect(page.locator("input[name=accountPassword]")).toHaveValue("");expect(state.writes.at(-1).body.mustChangePassword).toBe(true);
  expect(await page.locator("img[src=x]").count()).toBe(0);expect(state.errors).toEqual([]);
  await page.setViewportSize({width:390,height:844});expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1)).toBe(true);
});


test("shared knowledge policy and documents persist with explicit reader and Agent scope", async ({page}) => {
  const state=await fixture(page);state.organization={...state.organization,revision:1,managed:true};state.roles=[{id:"reader",revision:1,name:"Reader",enabled:true,permissions:["knowledge:read"],allowedAgents:["default"],updatedAt:0}];
  await login(page);await adminNavigate(page,"#admin-nav-organization");await chooseTenant(page);
  const panel=page.getByRole("region",{name:"共享知识库"});
  await panel.locator("input[name=libraryId]").fill("team");await panel.locator("input[name=libraryName]").fill("团队手册");await panel.locator("textarea[name=libraryReaders]").fill("alice, bob");
  await expect(panel.getByRole("button",{name:"保存知识库",exact:true})).toBeDisabled();
  await panel.getByLabel("知识库 Agent default",{exact:true}).check();await panel.getByLabel("知识库读者角色 reader",{exact:true}).check();await panel.getByRole("button",{name:"保存知识库",exact:true}).click();
  await expect(panel.getByLabel("选择知识库")).toHaveValue("team");await expect(panel.locator("input[name=libraryId]")).toHaveAttribute("readonly","");
  expect(state.libraries[0].readUsers).toEqual(["alice","bob"]);expect(state.libraries[0].readRoles).toEqual(["reader"]);expect(state.libraries[0].allowedAgents).toEqual(["default"]);
  await panel.locator("input[name=sharedDocumentTitle]").fill("Orchid manual");await panel.locator("textarea[name=sharedDocumentContent]").fill("orchid shared content");await panel.getByRole("button",{name:"添加共享文档",exact:true}).click();
  await expect(panel.getByRole("button",{name:"删除共享文档 Orchid manual",exact:true})).toBeVisible();expect(state.libraries[0].revision).toBe(2);
  await page.screenshot({path:test.info().outputPath("shared-knowledge-desktop.png"),fullPage:true});
  await page.setViewportSize({width:390,height:844});await expect.poll(()=>page.evaluate(()=>document.documentElement.scrollWidth<=window.innerWidth)).toBe(true);
  await page.screenshot({path:test.info().outputPath("shared-knowledge-mobile.png"),fullPage:true});await page.setViewportSize({width:1280,height:720});
  state.knowledgeConflict=true;await panel.locator("input[name=libraryName]").fill("保留未保存草稿");await panel.getByRole("button",{name:"保存知识库",exact:true}).click();await expect(panel.getByRole("alert")).toContainText("配置已被其他管理员修改");await expect(panel.locator("input[name=libraryName]")).toHaveValue("保留未保存草稿");
  state.knowledgeConflict=false;await panel.getByRole("button",{name:"重新加载知识库",exact:true}).click();await expect(panel.locator("input[name=libraryName]")).toHaveValue("团队手册");
  await panel.getByRole("button",{name:"删除共享文档 Orchid manual",exact:true}).click();await expect(panel.getByRole("button",{name:"删除共享文档 Orchid manual",exact:true})).toHaveCount(0);expect(state.libraries[0].revision).toBe(3);expect(state.errors).toEqual([]);
});

test('management shares the light neutral conversation palette and routing settings preserve revisions',async({page})=>{
 await fixture(page);let config={revision:0,policy:{id:'native-chat',version:'1',rules:[],defaultTarget:{id:'default',version:'current'}},requirements:{}};
 await page.route('**/api/admin/console/chat-routing',async route=>{
  if(route.request().method()==='PUT'){const body=route.request().postDataJSON();expect(body.revision).toBe(config.revision);config={...body,revision:body.revision+1};}
  await route.fulfill({json:config});
 });
 await login(page);await expect(page.locator('body')).toHaveClass(/light/);await expect(page.locator('body')).not.toHaveClass(/dark/);
 await expect(page.locator('body')).toHaveAttribute('data-accent-color','gray');
 const colors=await page.locator('.semi-admin-sider').evaluate(el=>({bg:getComputedStyle(el).backgroundColor,text:getComputedStyle(el).color}));
 expect(Number(colors.bg.match(/\d+/)[0])).toBeGreaterThan(200);expect(colors.text).not.toBe(colors.bg);
 await page.getByText('自动分派与执行预检',{exact:true}).click();await expect(page.getByLabel('对话路由与预检配置')).toContainText('native-chat');
 await page.getByRole('button',{name:'保存路由与预检',exact:true}).click();await expect(page.getByText('已保存，下一次提交将使用新的预检要求；已有对话不会自动换 Agent。')).toBeVisible();
 expect(config.revision).toBe(1);await page.screenshot({path:'/tmp/stream-agent-light-admin.png',fullPage:true});
});

test('a sole interactive space is selected automatically and shared across settings without a tenant input',async({page})=>{
 await fixture(page);await login(page);await adminNavigate(page,"#admin-nav-accounts");
 await expect(page.locator('.admin-tenant-current')).toContainText('engineering');await expect(page.getByLabel('租户 ID',{exact:true})).toHaveCount(0);
 await adminNavigate(page,"#admin-nav-quota");await expect(page.locator('input[name=maxConnections]')).toBeVisible();await expect(page.getByLabel('租户 ID',{exact:true})).toHaveCount(0);
 await page.getByRole('button',{name:'管理其他空间'}).click();await expect(page.getByLabel('租户 ID',{exact:true})).toBeVisible();await expect(page.getByLabel('显示应用与系统资源租户')).not.toBeChecked();
 await page.screenshot({path:'/tmp/stream-agent-default-space-admin.png',fullPage:true});
});
test('multiple or incomplete tenant pages never silently select the first tenant',async({page})=>{
 const state=await fixture(page);let more=true;
 await page.route('**/api/admin/console/tenants?**',route=>route.fulfill({json:{items:more?[{tenantId:'engineering',userCount:1,sessionCount:0,activeRuns:0}]:[{tenantId:'engineering',userCount:1},{tenantId:'finance',userCount:1}],hasMore:more,offset:0,limit:50}}));
 await login(page);await adminNavigate(page,"#admin-nav-quota");await expect(page.getByLabel('租户 ID',{exact:true})).toBeVisible();await expect(page.locator('input[name=maxConnections]')).toHaveCount(0);expect(state.writes).toHaveLength(0);
 await page.getByRole('button',{name:/engineering/}).click();await expect(page.locator('input[name=maxConnections]')).toBeVisible();
 await adminNavigate(page,"#admin-nav-accounts");await expect(page.getByLabel('租户 ID',{exact:true})).toHaveValue('engineering');
 more=false;await page.reload();await openAdminSettings(page);await adminNavigate(page,"#admin-nav-quota");await expect(page.getByLabel('租户 ID',{exact:true})).toHaveValue('');await expect(page.locator('input[name=maxConnections]')).toHaveCount(0);
});


test('Agent display name is optional and an empty name falls back to its ID',async({page})=>{
 const state=await fixture(page);await login(page);await page.locator('#admin-new-agent').click();
 await page.locator('input[name=id]').fill('unnamed-helper');await expect(page.locator('input[name=name]')).not.toHaveAttribute('required','');
 await page.locator('input[name=name]').fill('');await page.locator('#admin-agent-save').click();
 await expect(page.getByText('Agent「unnamed-helper」已创建。',{exact:true})).toBeVisible();expect(state.agents.find(a=>a.id==='unnamed-helper').name).toBe('unnamed-helper');
});

// Shell coverage keeps real clickable ids, content assertions and portal errors observable.
const shellPages = [
  ['workbench','工作台'], ['capability-gaps','能力需求'], ['alerts','告警与自愈记录'],
  ['integrations','应用接入'], ['audit','操作审计'], ['organization','组织与角色'],
  ['accounts','登录账号'], ['users','用户权限'], ['quota','资源与配额'],
];
const shellShots = '/tmp/semi-step2-shots';
const shellEvidence = '/tmp/sa-semi-step2-evidence';
async function shellFixture(page) {
  const {mkdir} = await import('node:fs/promises');
  await mkdir(shellShots,{recursive:true});await mkdir(shellEvidence,{recursive:true});
  const state = await fixture(page);state.logged = true;
  const consoleMessages = [];
  page.on('console', message => {if(['warning','error'].includes(message.type()))consoleMessages.push({type:message.type(),text:message.text()});});
  await page.clock.install({time:Date.parse('2026-11-13T12:00:00Z')});
  await page.route('**/business-apps/repo-triage/api/**',route=>route.fulfill({json:{csrf:'review-proof',items:[],automatic_reviews:false}}));
  await page.route('**/api/admin/console/integrations/**',route=>route.fulfill({json:{items:[],nextCursor:null}}));
  await page.route('**/api/admin/console/execution-**',route=>route.fulfill({json:{items:[],nextCursor:null}}));
  await page.route('**/api/admin/console/retrieval-**',route=>route.fulfill({json:{items:[],nextCursor:null}}));
  await page.route('**/api/admin/console/capability-gaps**',route=>route.fulfill({json:{items:[],nextCursor:null,pendingCount:0}}));
  const event={id:'shell',fingerprint:'shell',alertname:'AgentScheduleExecutorOffline',status:'firing',severity:'critical',notify:'human',summary:'Schedule executor is offline',summaryZh:'周期任务执行器离线，需要人工检查连接。',description:'保留原始执行证据，确认实际恢复情况。',labels:{client_id:'review-service'},startsAt:Date.parse('2026-11-13T11:00:00Z'),endsAt:null,receivedAt:Date.parse('2026-11-13T12:00:00Z'),groupKey:'shell'};
  await page.route('**/api/admin/console/alerts**',route=>route.fulfill({json:new URL(route.request().url()).pathname.endsWith('/summary')?{items:[{alertname:event.alertname,last24h:1,last7d:1,currentlyFiring:1}]}:{items:[event],nextCursor:null}}));
  await page.goto(origin+'/admin/');
  await expect(page.locator('.workbench')).toBeVisible();
  return {state,consoleMessages};
}
async function shellShot(page,name) {
  await page.evaluate(()=>document.fonts.ready);
  await page.screenshot({path:`${shellShots}/${name}.png`,animations:'disabled'});
}
async function shellConsole(page,state,consoleMessages,name) {
  const {writeFile} = await import('node:fs/promises');
  await writeFile(`${shellEvidence}/console-${name}.json`,JSON.stringify({consoleMessages,pageerrors:state.errors},null,2));
  expect(state.errors).toEqual([]);expect(consoleMessages).toEqual([]);
}

test('Semi shell preserves all navigation ids, selection, submenu and persisted collapse',async({page})=>{
  await page.setViewportSize({width:1440,height:900});
  const {state,consoleMessages}=await shellFixture(page);
  for(const [id,label] of shellPages) {
    await adminNavigate(page,`#admin-nav-${id}`);
    await expect(page.getByRole('navigation',{name:'管理导航'}).locator(`#admin-nav-${id}`)).toHaveAttribute('aria-current','page');
    await expect(page.locator('.semi-admin-header').getByRole('heading',{name:label,exact:true})).toBeVisible();
    await expect(page.locator('[id^="admin-nav-"][aria-current="page"]')).toHaveCount(1);
    if(['organization','accounts','users','quota'].includes(id))await chooseTenant(page);
    await shellShot(page,`${id}-1440-light`);
  }
  const settings=page.getByRole('menuitem',{name:'设置',exact:true});
  await settings.click();await expect(settings).toHaveAttribute('aria-expanded','false');
  await settings.click();await expect(settings).toHaveAttribute('aria-expanded','true');
  await page.locator('.semi-navigation-collapse-btn button').click();
  await expect(page.locator('.semi-admin-sider')).toHaveCSS('width','60px');
  await page.locator('#admin-nav-alerts').hover();
  await expect(page.getByRole('tooltip')).toContainText('告警与自愈记录');
  await page.mouse.move(500,300);await shellShot(page,'sidebar-collapsed-1440-light');
  await page.reload();await expect(page.locator('.semi-admin-sider')).toHaveCSS('width','60px');
  await page.getByRole('menuitem',{name:'设置',exact:true}).hover();
  await page.locator('#admin-nav-accounts').click();
  await expect(page.locator('#admin-nav-accounts')).toHaveAttribute('aria-current','page');
  await page.locator('.semi-navigation-collapse-btn button').click();
  await expect(page.getByRole('menuitem',{name:'设置',exact:true})).toHaveAttribute('aria-expanded','true');
  await adminNavigate(page,'#admin-nav-workbench');
  await page.getByRole('button',{name:'切换暗色模式'}).click();
  await expect(page.locator('body')).toHaveAttribute('theme-mode','dark');
  await shellShot(page,'workbench-1440-dark');
  await adminNavigate(page,'#admin-nav-alerts');await shellShot(page,'alerts-1440-dark');
  await expect(page.getByRole('button',{name:'切换亮色模式'})).toHaveCount(1);
  await expect(page.locator('.alert-page-heading').getByRole('button',{name:/切换.*模式/})).toHaveCount(0);
  await shellConsole(page,state,consoleMessages,'desktop');
});

for(const theme of ['light','dark'])test(`Semi mobile menu closes after selection and follows ${theme} theme`,async({page})=>{
  await page.setViewportSize({width:390,height:844});
  const {state,consoleMessages}=await shellFixture(page);
  if(theme==='dark')await page.getByRole('button',{name:'切换暗色模式'}).click();
  await expect(page.locator('.semi-admin-sider')).toHaveCount(0);
  for(const id of ['workbench','alerts']) {
    await adminNavigate(page,`#admin-nav-${id}`);
    await shellShot(page,`${id}-390-${theme}`);
    expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
    await page.getByRole('button',{name:'菜单',exact:true}).click();
    await expect(page.getByRole('dialog',{name:'管理菜单',exact:true})).toBeVisible();
    await expect(page.locator(`#admin-nav-${id}`)).toHaveAttribute('aria-current','page');
    await shellShot(page,`${id}-390-${theme}-menu-open`);
    await page.keyboard.press('Escape');
    await expect(page.getByRole('button',{name:'菜单',exact:true})).toBeFocused();
  }
  // Every destination is clickable after opening the sheet; ids must be unique.
  for(const [id,label] of shellPages) {
    await adminNavigate(page,`#admin-nav-${id}`);
    await expect(page.locator('.semi-admin-header').getByRole('heading',{name:label,exact:true})).toBeVisible();
    await expect(page.getByRole('dialog',{name:'管理菜单',exact:true})).toHaveCount(0);
  }
  await page.setViewportSize({width:768,height:900});
  await expect(page.getByRole('button',{name:'菜单',exact:true})).toBeVisible();
  await page.getByRole('button',{name:'菜单',exact:true}).click();
  await page.setViewportSize({width:769,height:900});
  await expect(page.getByRole('button',{name:'菜单',exact:true})).toHaveCount(0);
  await expect(page.getByRole('dialog',{name:'管理菜单',exact:true})).toHaveCount(0);
  await expect(page.locator('#admin-nav-quota')).toHaveCount(1);
  await expect(page.locator('#admin-nav-quota')).toHaveAttribute('aria-current','page');
  await shellConsole(page,state,consoleMessages,`mobile-${theme}`);
});
