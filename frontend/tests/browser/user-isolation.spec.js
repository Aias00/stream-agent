import {accountAction} from "./browser-controls.js";
import { test, expect } from "@playwright/test";
import { spawn } from "node:child_process";
import { mkdtempSync, openSync, closeSync, existsSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { once } from "node:events";
import { createHmac, createHash } from "node:crypto";
import net from "node:net";

let server, origin;
const secret = "account-isolation-browser-secret-at-least-32-bytes";
const java = process.env.JAVA_HOME
  ? join(process.env.JAVA_HOME, "bin/java")
  : existsSync("/opt/homebrew/opt/openjdk@21/bin/java")
    ? "/opt/homebrew/opt/openjdk@21/bin/java"
    : "java";
const tenant = "tenant-accounts";
const accountKey = (user) =>
  createHash("sha256")
    .update(tenant + "\0" + user)
    .digest("hex");
const dbName = (user) => "stream-agent-account-" + accountKey(user);
function token(user, ttl = 300) {
  const header = Buffer.from(
      JSON.stringify({ alg: "HS256", typ: "JWT" }),
    ).toString("base64url"),
    payload = Buffer.from(
      JSON.stringify({
        iss: "accounts-browser",
        aud: "stream-agent",
        sub: user,
        tenant_id: tenant,
        display_name: user,
        scope: "runs:read runs:execute runs:cancel",
        exp: Math.floor(Date.now() / 1000) + ttl,
      }),
    ).toString("base64url");
  return `${header}.${payload}.${createHmac("sha256", secret).update(`${header}.${payload}`).digest("base64url")}`;
}
async function login(page, user) {
  await expect(page.locator("#account-gate")).toBeVisible();
  const jwt=token(user);await page.locator("#identity-token").fill(jwt);
  await page.locator("#identity-login button[type=submit]").click();
  await expect(page.locator("#status")).toContainText("已连接");
  await expect(page.locator("[data-account-key]")).toHaveAttribute(
    "data-account-key",
    accountKey(user),
  );
  return jwt;
}
async function logout(page) {
  await accountAction(page,"#logout-account");
  await expect(page.locator("#account-gate")).toBeVisible();
  await expect(page.locator("#log")).toHaveCount(0);
}
async function state(page, user, key = "session") {
  return page.evaluate(
    ({ name, key }) =>
      new Promise((resolve, reject) => {
        const open = indexedDB.open(name, 2);
        open.onsuccess = () => {
          const db = open.result,
            read = db.transaction("state").objectStore("state").get(key);
          read.onsuccess = () => {
            resolve(read.result);
            db.close();
          };
          read.onerror = () => reject(read.error);
        };
        open.onerror = () => reject(open.error);
      }),
    { name: dbName(user), key },
  );
}
async function submit(page, text) {
  await page.locator("#text").fill(text);
  await page.locator("#send").click();
}
async function complete(page) {
  await expect(page.locator("[data-run-id]").last()).toHaveAttribute(
    "data-run-status",
    "COMPLETED",
  );
}
async function createSession(user) {
  const response = await fetch(origin + "/api/sessions", {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      Authorization: "Bearer " + token(user),
    },
    body: JSON.stringify({ client_stream_id: crypto.randomUUID() }),
  });
  expect(response.status).toBe(200);
  return response.json();
}

test.beforeEach(async () => {
  const directory = mkdtempSync(join(tmpdir(), "stream-agent-accounts-")),
    socket = net.createServer();
  await new Promise((resolve) => socket.listen(0, "127.0.0.1", resolve));
  const port = socket.address().port;
  await new Promise((resolve) => socket.close(resolve));
  origin = `http://127.0.0.1:${port}`;
  const fd = openSync(join(directory, "server.log"), "a");
  server = spawn(
    java,
    [
      "-jar",
      (process.env.AGENT_TEST_JAR || "target/stream-agent-0.1.0-SNAPSHOT.jar"),
      `--server.port=${port}`,
      "--agent.grpc.port=0",
      "--agent.models.mode=fake",
      "--agent.models.tts-enabled=false",
      "--agent.kafka.enabled=false",
      "--agent.redis.enabled=false",
      "--agent.auth.enabled=true",
      `--agent.auth.jwt-secret=${secret}`,
      "--agent.auth.issuer=accounts-browser",
      "--agent.auth.audience=stream-agent",
      `--spring.datasource.url=jdbc:h2:file:${join(directory, "database")};MODE=MySQL;WRITE_DELAY=0;MAX_COMPACT_TIME=60000;DB_CLOSE_ON_EXIT=FALSE`,
    ],
    { stdio: ["ignore", fd, fd] },
  );
  closeSync(fd);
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
});
test.afterEach(async ({context}) => {
  await context.close();
  if (server?.exitCode === null) {
    const exited = once(server, "exit");
    server.kill("SIGTERM");
    await exited;
  }
});

test("identity verification gates every database read and a reload hides cached history until fresh login", async ({
  page,
}) => {
  await page.addInitScript(() => {
    window.__chatDatabaseOpens = [];
    const open = IDBFactory.prototype.open;
    IDBFactory.prototype.open = function (name, ...args) {
      window.__chatDatabaseOpens.push(name);
      return open.call(this, name, ...args);
    };
  });
  await page.goto(origin);
  await expect(page.locator("#account-gate")).toBeVisible();
  expect(await page.evaluate(() => window.__chatDatabaseOpens)).toEqual([]);
  await page.locator("#identity-token").fill("invalid-jwt");
  await page.locator("#identity-login button[type=submit]").click();
  await expect(page.locator("#identity-token")).toHaveValue("");
  await expect(page.locator("#account-gate")).toBeVisible();
  expect(await page.evaluate(() => window.__chatDatabaseOpens)).toEqual([]);
  const jwt=await login(page, "alice");
  await submit(page, "Alice的私有页面内容");
  await complete(page);
  const before = await state(page, "alice");
  await page.reload();
  await expect(page.locator("#account-gate")).toBeVisible();
  await expect(
    page.getByText("Alice的私有页面内容", { exact: false }),
  ).toHaveCount(0);
  expect(await page.evaluate(() => window.__chatDatabaseOpens)).toEqual([]);
  await login(page, "alice");
  expect((await state(page, "alice")).credentials).toEqual(before.credentials);
  await expect(page.locator("#log")).toContainText("Alice的私有页面内容");
  const stored = await page.evaluate(
    (name) =>
      new Promise((resolve, reject) => {
        const open = indexedDB.open(name, 2);
        open.onsuccess = () => {
          const db = open.result,
            get = db.transaction("state").objectStore("state").getAll();
          get.onsuccess = () => {
            resolve(JSON.stringify(get.result));
            db.close();
          };
        };
        open.onerror = () => reject(open.error);
      }),
    dbName("alice"),
  );
  expect(stored).not.toContain(jwt);
  expect(stored).not.toContain("identity_token");
});

test("explicit account switching preserves the owner outbox while another account sees no old history or capabilities", async ({
  page,
}) => {
  let hold = true;
  const sent = [];
  await page.routeWebSocket("**/ws", (route) => {
    const upstream = route.connectToServer();
    route.onMessage((message) => {
      if (typeof message === "string") {
        const value = JSON.parse(message);
        if (value.type === "text.submit") {
          sent.push(value);
          if (hold && value.text === "Alice未确认消息") return;
        }
      }
      upstream.send(message);
    });
  });
  await page.goto(origin);
  await login(page, "alice");
  await submit(page, "Alice已完成的秘密");
  await complete(page);
  await submit(page, "Alice未确认消息");
  await expect(page.locator("#pending")).toContainText("本地未确认命令 1");
  const alice = await state(page, "alice"),
    pending = alice.pending[0];
  await accountAction(page,"#switch-account");
  await expect(page.locator("#account-gate")).toBeVisible();
  await expect(page.locator("#log")).toHaveCount(0);
  await login(page, "bob");
  await expect(page.locator("#log")).not.toContainText("Alice");
  await expect(page.locator("button[data-conversation-id]")).toHaveCount(1);
  expect((await state(page, "bob")).credentials.session_id).not.toBe(
    alice.credentials.session_id,
  );
  const c = alice.credentials;
  const denied = await fetch(origin + "/api/sessions/" + c.session_id, {
    headers: {
      Authorization: "Bearer " + c.resume_token,
      "X-Client-Stream": c.client_stream_id,
      "X-Identity-Token": "Bearer " + token("bob"),
    },
  });
  expect([401, 403]).toContain(denied.status);
  const stolenResume=await page.evaluate(({credentials,jwt})=>new Promise(resolve=>{
    const socket=new WebSocket(`${location.protocol==='https:'?'wss:':'ws:'}//${location.host}/ws`);let done=false;const events=[];
    const finish=result=>{if(done)return;done=true;clearTimeout(timer);socket.close();resolve({result,events});};
    const timer=setTimeout(()=>finish('timeout'),4000);
    socket.onopen=()=>socket.send(JSON.stringify({type:'session.resume',...credentials,last_server_seq:0,identity_token:jwt}));
    socket.onmessage=event=>{if(typeof event.data==='string'){const message=JSON.parse(event.data);events.push(message);if(message.type==='session.ready'||message.type==='text.delta')finish('leaked');if(message.type==='command.nack'&&message.text==='unauthorized'&&Number(message.server_seq||0)===0)finish('denied');}};
    socket.onclose=event=>finish(`closed:${event.code}`);socket.onerror=()=>finish('transport-error');
  }),{credentials:c,jwt:token('bob')});
  expect(stolenResume.result).toBe('closed:4401');
  expect(stolenResume.events.every(event=>event.type!=='session.ready'&&event.type!=='text.delta')).toBe(true);
  await submit(page, "Bob自己的对话");
  await complete(page);
  const bob = await state(page, "bob");
  await logout(page);
  hold = false;
  await login(page, "alice");
  await expect(page.locator("#pending")).toContainText("本地未确认命令 0");
  await complete(page);
  await expect(page.locator("#log")).toContainText("Alice已完成的秘密");
  await expect(page.locator("#log")).not.toContainText("Bob自己的对话");
  expect((await state(page, "alice")).credentials).toEqual(alice.credentials);
  const retries = sent.filter(
    (command) => command.command_id === pending.command_id,
  );
  expect(retries).toHaveLength(2);
  expect(
    retries.every((command) => command.client_seq === pending.client_seq),
  ).toBe(true);
  expect((await state(page, "bob")).credentials).toEqual(bob.credentials);
});

test("account-scoped writers permit different accounts in separate tabs and logout leaves other accounts connected", async ({
  context,
}) => {
  const alice = await context.newPage(),
    bob = await context.newPage();
  await alice.goto(origin);
  await login(alice, "alice");
  await bob.goto(origin);
  await login(bob, "bob");
  await submit(alice, "并行账号Alice");
  await complete(alice);
  await submit(bob, "并行账号Bob");
  await complete(bob);
  await logout(alice);
  await expect(bob.locator("#status")).toContainText("已连接");
  await expect(bob.locator("#log")).toContainText("并行账号Bob");
  await expect(bob.locator("#log")).not.toContainText("并行账号Alice");
  await alice.close();
  await bob.close();
});

test("JWT expiration removes cached content and pending data remains in the owner partition", async ({
  page,
}) => {
  await page.goto(origin);
  await page.locator("#identity-token").fill(token("alice", 5));
  await page.locator("#identity-login button[type=submit]").click();
  await expect(page.locator("#status")).toContainText("已连接");
  await submit(page, "到期前的私有内容");
  await complete(page);
  const before = await state(page, "alice");
  await expect(page.locator("#account-gate")).toBeVisible({ timeout: 8000 });
  await expect(page.locator("#log")).toHaveCount(0);
  await expect(
    page.getByText("到期前的私有内容", { exact: false }),
  ).toHaveCount(0);
  expect((await state(page, "alice")).credentials).toEqual(before.credentials);
  await login(page, "alice");
  await expect(page.locator("#log")).toContainText("到期前的私有内容");
});

test("legacy mixed-account migration verifies ownership, retries failures, and moves only matching outbox and audio atomically", async ({
  page,
}) => {
  const alice = await createSession("alice"),
    bob = await createSession("bob");
  await page.goto(origin + "/api/config");
  await page.evaluate(
    async ({ alice, bob }) => {
      const db = await new Promise((resolve, reject) => {
        const open = indexedDB.open("stream-agent-v2", 2);
        open.onupgradeneeded = () => {
          open.result.createObjectStore("state");
          open.result.createObjectStore("audio");
        };
        open.onsuccess = () => resolve(open.result);
        open.onerror = () => reject(open.error);
      });
      const make = (credentials, owner) => ({
        credentials: {
          ...credentials,
          identity_token: "MUST_NOT_MIGRATE_AUTH_TOKEN",
        },
        pending: [
          {
            type: "text.submit",
            command_id: owner + "-pending",
            client_seq: 1,
            text: owner + "待发",
            delivery: "never_sent",
          },
        ],
        next_seq: 2,
        cursor: 0,
        runs: [],
        audio_pending: [
          {
            seq: 101,
            output_seq: 1,
            generation: "g",
            event_id: owner + "audio",
            length: 2,
            pts_ms: 0,
          },
        ],
        played: {},
        discarded: {},
        conversation: {
          title: owner + "旧会话",
          created_at: 1,
          updated_at: 1,
          custom_title: true,
        },
      });
      await new Promise((resolve, reject) => {
        const tx = db.transaction(["state", "audio"], "readwrite"),
          store = tx.objectStore("state");
        store.put(make(bob, "Bob"), "session");
        store.put(make(alice, "Alice"), "conversation:" + alice.session_id);
        store.put(make(bob, "Bob"), "conversation:" + bob.session_id);
        store.put(
          [
            { id: alice.session_id, title: "Alice旧会话", updated_at: 1 },
            { id: bob.session_id, title: "Bob旧会话", updated_at: 1 },
          ],
          "conversations",
        );
        tx.objectStore("audio").put(
          { bytes: new Uint8Array([4, 8]).buffer, length: 2 },
          [alice.session_id, 101],
        );
        tx.objectStore("audio").put(
          { bytes: new Uint8Array([6, 9]).buffer, length: 2 },
          101,
        );
        tx.oncomplete = resolve;
        tx.onabort = () => reject(tx.error);
      });
      db.close();
    },
    { alice, bob },
  );
  let failures = 0,
    creates = 0;
  page.on("request", (request) => {
    if (
      request.method() === "POST" &&
      request.url() === origin + "/api/sessions"
    )
      creates++;
  });
  await page.route(`**/api/sessions/${alice.session_id}/owner`, (route) => {
    if (failures++ === 0)
      return route.fulfill({
        status: 503,
        contentType: "application/json",
        body: "{}",
      });
    return route.continue();
  });
  await page.routeWebSocket("**/ws", (route) => {
    const upstream = route.connectToServer();
    route.onMessage((message) => {
      if (
        typeof message === "string" &&
        JSON.parse(message).type === "text.submit"
      )
        return;
      upstream.send(message);
    });
  });
  await page.goto(origin);
  await login(page, "alice");
  await expect(page.locator("#pending")).toContainText("本地未确认命令 1");
  const moved = await state(page, "alice");
  expect(moved.credentials.session_id).toBe(alice.session_id);
  expect(moved.pending[0].command_id).toBe("Alice-pending");
  expect(moved.audio_pending[0].seq).toBe(101);
  expect(JSON.stringify(moved)).not.toContain("MUST_NOT_MIGRATE_AUTH_TOKEN");
  expect(creates).toBe(0);
  expect(failures).toBeGreaterThanOrEqual(2);
  await expect(page.locator("button[data-conversation-id]")).toHaveCount(1);
  await expect(page.locator(".sidebar")).not.toContainText("Bob旧会话");
  const migration = await page.evaluate(
    async ({ name, alice, bob }) => {
      const open = (name) =>
        new Promise((resolve) => {
          const request = indexedDB.open(name, 2);
          request.onsuccess = () => resolve(request.result);
        });
      const source = await open("stream-agent-v2"),
        target = await open(name);
      const get = (db, store, key) =>
        new Promise((resolve) => {
          const request = db.transaction(store).objectStore(store).get(key);
          request.onsuccess = () => resolve(request.result);
        });
      const result = {
        sourceAlice: await get(source, "state", "conversation:" + alice),
        sourceBob: await get(source, "state", "conversation:" + bob),
        sourceAudio: await get(source, "audio", 101),
        targetAudio: await get(target, "audio", [alice, 101]),
      };
      source.close();
      target.close();
      return {
        sourceAlice: !!result.sourceAlice,
        sourceBob: !!result.sourceBob,
        sourceAudio: !!result.sourceAudio,
        targetAudio: Array.from(new Uint8Array(result.targetAudio.bytes)),
      };
    },
    { name: dbName("alice"), alice: alice.session_id, bob: bob.session_id },
  );
  expect(migration).toEqual({
    sourceAlice: false,
    sourceBob: true,
    sourceAudio: true,
    targetAudio: [4, 8],
  });
});
