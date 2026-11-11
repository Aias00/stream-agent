import { test, expect } from "@playwright/test";
import { spawn } from "node:child_process";
import { mkdtempSync, openSync, closeSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { once } from "node:events";
import net from "node:net";

let server, origin, admin;
const initialPassword = "initial browser password 123", changedPassword = "changed browser password 456";
const adminKey = "local-login-browser-bootstrap-key-at-least-32-bytes";
test.beforeAll(async () => {
  const directory = mkdtempSync(join(tmpdir(), "stream-agent-login-")), socket = net.createServer();
  await new Promise(resolve => socket.listen(0,"127.0.0.1",resolve));const port=socket.address().port;await new Promise(resolve=>socket.close(resolve));
  origin=`http://127.0.0.1:${port}`;const fd=openSync(join(directory,"server.log"),"a");
  server=spawn(process.env.JAVA_HOME ? join(process.env.JAVA_HOME,"bin/java") : "java",[
    "-jar",(process.env.AGENT_TEST_JAR || "target/stream-agent-0.1.0-SNAPSHOT.jar"),`--server.port=${port}`,"--agent.grpc.port=0",
    "--agent.models.mode=fake","--agent.models.tts-enabled=false","--agent.kafka.enabled=false","--agent.redis.enabled=false",
    "--agent.auth.enabled=true","--agent.auth.jwt-secret=","--agent.auth.issuer=","--agent.auth.audience=","--agent.auth.jwk-set-uri=",
    "--agent.login.enabled=true","--agent.login.cookie-secure=false",`--agent.login.public-origin=${origin}`,"--agent.login.access-ttl-ms=30000","--agent.login.max-active-tokens=4","--agent.login.max-active-sessions=3",
    "--agent.admin.console-enabled=true",`--agent.admin.key=${adminKey}`,"--agent.admin.cookie-secure=false",`--agent.admin.public-origin=${origin}`,
    `--spring.datasource.url=jdbc:h2:file:${join(directory,"database")};MODE=MySQL;WRITE_DELAY=0;DB_CLOSE_ON_EXIT=FALSE`,
  ],{stdio:["ignore",fd,fd]});closeSync(fd);
  await expect.poll(async()=>{try{return (await fetch(origin+"/api/config")).status;}catch{return 0;}},{timeout:25000,message:`see ${directory}/server.log`}).toBe(200);
  const response=await fetch(origin+"/api/admin/console/login",{method:"POST",headers:{Origin:origin,"Content-Type":"application/json"},body:JSON.stringify({key:adminKey})});expect(response.status).toBe(200);
  const session=await response.json(),cookie=response.headers.get("set-cookie").split(";")[0];
  admin=async(path,method="GET",body)=>{
    const r=await fetch(origin+"/api/admin/console"+path,{method,headers:{Origin:origin,Cookie:cookie,"X-CSRF-Token":session.csrfToken,"Content-Type":"application/json"},...(body?{body:JSON.stringify(body)}:{})});
    expect(r.status,await r.clone().text()).toBeLessThan(300);return r.json();
  };
});
test.afterAll(async()=>{if(server?.exitCode===null){const exited=once(server,"exit");server.kill("SIGTERM");await exited;}});
async function provision(tenant,change=false){
  await admin(`/tenants/${tenant}/organization`,"PUT",{tenantId:tenant,revision:0,name:tenant,managed:true,enabled:true,updatedAt:0});
  await admin(`/tenants/${tenant}/roles/member`,"PUT",{id:"member",revision:0,name:"Member",enabled:true,permissions:["runs:read","runs:execute","runs:cancel"],allowedAgents:["default"],updatedAt:0});
  return createAccount(tenant,"alice",change);
}
async function createAccount(tenant,name,change=false){return admin(`/tenants/${tenant}/accounts`,"POST",{loginName:name,displayName:name,password:initialPassword,mustChangePassword:change,roleIds:["member"]});}
async function login(page,tenant,name="alice",password=initialPassword){
  await expect(page.locator("#login-tenant")).toBeVisible();await page.locator("#login-tenant").fill(tenant);await page.locator("#login-name").fill(name);await page.locator("#login-password").fill(password);await page.locator("#account-login-submit").click();
}
async function connected(page){await expect(page.locator("#status")).toContainText("已连接");}
async function chat(page,text){await page.locator("#text").fill(text);await page.locator("#send").click();await expect(page.locator("[data-run-id]").last()).toHaveAttribute("data-run-status","COMPLETED");}

for(const status of [502,503])test(`login service ${status} preserves account input and clears the submitted password`,async({page})=>{
  const tenant=`browser-unavailable-${status}`;await provision(tenant);await page.goto(origin);
  await page.route("**/api/login/password",route=>route.fulfill({status,contentType:status===503?"application/json":"text/html",
    body:status===503?'{"error":"database_unavailable"}':'<h1>Bad Gateway</h1>'}));
  await login(page,tenant);
  await expect(page.locator("#account-login").getByRole("alert")).toHaveText("登录服务暂时不可用，请稍后重试。");
  await expect(page.locator("#login-password")).toHaveValue("");
  await expect(page.locator("#login-tenant")).toHaveValue(tenant);await expect(page.locator("#login-name")).toHaveValue("alice");
  await expect(page.locator("#account-login-submit")).toBeEnabled();
  await page.unroute("**/api/login/password");await page.locator("#login-password").fill(initialPassword);
  await page.locator("#account-login-submit").click();await connected(page);
});

test("first password change, cookie restore and explicit logout keep credentials out of browser storage",async({page})=>{
  const tenant="browser-change";await provision(tenant,true);await page.goto(origin);await login(page,tenant);
  await expect(page.getByRole("heading",{name:"首次登录：设置新密码"})).toBeVisible();await expect(page.locator("#login-password")).toHaveValue("");
  await expect(page.locator("#text")).toHaveCount(0);
  await page.locator("#login-password").fill(initialPassword);await page.locator("#login-new-password").fill(changedPassword);await page.locator("#login-confirm-password").fill(changedPassword);
  const issued=page.waitForResponse(r=>r.url().endsWith("/api/login/password/change"));await page.locator("#account-login-submit").click();const result=await(await issued).json();await connected(page);
  await chat(page,"saved local account conversation");await page.reload();await connected(page);await expect(page.locator("#log")).toContainText("saved local account conversation");
  const saved=await page.evaluate(async()=>{
    const dbs=await indexedDB.databases(), records=[];
    for(const {name} of dbs){const db=await new Promise((resolve,reject)=>{const r=indexedDB.open(name);r.onsuccess=()=>resolve(r.result);r.onerror=()=>reject(r.error);});
      for(const store of db.objectStoreNames){records.push(await new Promise((resolve,reject)=>{const r=db.transaction(store).objectStore(store).getAll();r.onsuccess=()=>resolve(r.result);r.onerror=()=>reject(r.error);}));}db.close();}
    return JSON.stringify({records,local:{...localStorage},session:{...sessionStorage}});
  });
  for(const secret of [initialPassword,changedPassword,result.accessToken,result.csrfToken])expect(saved).not.toContain(secret);
  const cookie=(await page.context().cookies()).find(c=>c.name==="stream_user_login");expect(cookie.httpOnly).toBe(true);expect(cookie.path).toBe("/api/login");
  await page.locator("#logout-account").click();await expect(page.locator("#login-tenant")).toBeVisible();await expect(page.locator("#log")).toHaveCount(0);
  expect((await page.context().cookies()).some(c=>c.name==="stream_user_login")).toBe(false);
  await page.reload();await expect(page.locator("#login-tenant")).toBeVisible();await login(page,tenant,"alice",changedPassword);await connected(page);await expect(page.locator("#log")).toContainText("saved local account conversation");
});

test("account security changes a voluntary password, revokes old access and restores history",async({page})=>{
  const tenant="browser-self-password";await provision(tenant);await page.goto(origin);
  const issued=page.waitForResponse(r=>r.url().endsWith("/api/login/password"));await login(page,tenant);const old=await(await issued).json();await connected(page);await chat(page,"history survives voluntary password change");
  await page.locator("#account-security").click();const dialog=page.getByRole("dialog",{name:"账号安全"});
  await dialog.getByLabel("当前密码",{exact:true}).fill(initialPassword);await dialog.getByLabel("新密码",{exact:true}).fill(changedPassword);await dialog.getByLabel("确认新密码").fill(changedPassword);
  const change=page.waitForResponse(r=>r.url().endsWith("/api/login/password/change"));await dialog.getByRole("button",{name:"更新密码",exact:true}).click();expect((await change).status()).toBe(200);
  await expect(dialog).toHaveCount(0);await connected(page);await expect(page.locator("#log")).toContainText("history survives voluntary password change");await chat(page,"new credential connection works");
  const rejected=await fetch(origin+"/api/identity",{headers:{Authorization:"Bearer "+old.accessToken}});expect(rejected.status).toBe(401);
  await page.locator("#logout-account").click();await login(page,tenant,"alice",initialPassword);await expect(page.locator("#account-login").getByRole("alert")).toBeVisible();await login(page,tenant,"alice",changedPassword);await connected(page);
});

test("account security rejects another account cookie and clears passwords after a failed attempt",async({page,context})=>{
  const tenant="browser-self-password-guard";await provision(tenant);await createAccount(tenant,"bob");await page.goto(origin);await login(page,tenant);await connected(page);
  await page.locator("#account-security").click();let dialog=page.getByRole("dialog",{name:"账号安全"});
  await dialog.getByLabel("当前密码",{exact:true}).fill("wrong password");await dialog.getByLabel("新密码",{exact:true}).fill(changedPassword);await dialog.getByLabel("确认新密码").fill(changedPassword);await dialog.getByRole("button",{name:"更新密码",exact:true}).click();await expect(dialog.getByRole("alert")).toBeVisible();
  for(const name of ["当前密码","新密码","确认新密码"])await expect(dialog.getByLabel(name,{exact:true})).toHaveValue("");await dialog.getByRole("button",{name:"关闭",exact:true}).click();
  const bob=await context.newPage();await bob.addInitScript(()=>sessionStorage.setItem("stream-agent-login-manual","1"));await bob.goto(origin);await login(bob,tenant,"bob");await connected(bob);
  await page.locator("#account-security").click();dialog=page.getByRole("dialog",{name:"账号安全"});await expect(dialog.getByRole("alert")).toContainText("其他账户");await expect(dialog.getByLabel("当前密码",{exact:true})).toHaveCount(0);
});

test("password change rejects a cookie switch after the session check was read",async({page,context})=>{
  const tenant="browser-password-cookie-race";await provision(tenant);await createAccount(tenant,"bob");await page.goto(origin);
  const initial=page.waitForResponse(r=>r.url().endsWith("/api/login/password"));await login(page,tenant);const alice=await(await initial).json();await connected(page);
  await page.locator("#account-security").click();const dialog=page.getByRole("dialog",{name:"账号安全"});
  await dialog.getByLabel("当前密码",{exact:true}).fill(initialPassword);await dialog.getByLabel("新密码",{exact:true}).fill(changedPassword);await dialog.getByLabel("确认新密码").fill(changedPassword);
  let notify,release;const checked=new Promise(resolve=>notify=resolve),resume=new Promise(resolve=>release=resolve);let intercepted=false;
  await page.route("**/api/login/session",async route=>{if(intercepted)return route.continue();intercepted=true;const response=await route.fetch();notify();await resume;await route.fulfill({response});});
  const changed=page.waitForResponse(r=>r.url().endsWith("/api/login/password/change"));await dialog.getByRole("button",{name:"更新密码",exact:true}).click();await checked;
  const bob=await context.newPage();
  try {
    await bob.addInitScript(()=>sessionStorage.setItem("stream-agent-login-manual","1"));await bob.goto(origin);const issued=bob.waitForResponse(r=>r.url().endsWith("/api/login/password"));await login(bob,tenant,"bob");const other=await(await issued).json();await connected(bob);
    release();expect((await changed).status()).toBe(403);await expect(dialog.getByRole("alert")).toBeVisible();
    for(const token of [alice.accessToken,other.accessToken])expect((await fetch(origin+"/api/identity",{headers:{Authorization:"Bearer "+token}})).status).toBe(200);
    await dialog.getByRole("button",{name:"关闭",exact:true}).click();await chat(page,"alice survives rejected password race");await chat(bob,"bob survives rejected password race");
  }finally{release();await bob.close();await page.unroute("**/api/login/session");}
});

test("account security revokes another browser login while the current login keeps working",async({page,browser})=>{
  const tenant="browser-device-revoke";await provision(tenant);await page.goto(origin);await login(page,tenant);await connected(page);
  const second=await browser.newContext();
  try {
    const other=await second.newPage();await other.goto(origin);const issued=other.waitForResponse(r=>r.url().endsWith("/api/login/password"));await login(other,tenant);const old=await(await issued).json();await connected(other);
    await page.locator("#account-security").click();const dialog=page.getByRole("dialog",{name:"账号安全"}),sessions=dialog.getByRole("region",{name:"登录会话"});
    await expect(sessions.locator("li")).toHaveCount(2);await expect(sessions.getByText(/当前登录/).last()).toBeVisible();
    const revoke=page.waitForResponse(r=>r.url().endsWith("/revoke"));await sessions.getByRole("button",{name:"撤销此登录"}).click();expect((await revoke).status()).toBe(204);await expect(sessions.locator("li")).toHaveCount(1);
    expect((await fetch(origin+"/api/identity",{headers:{Authorization:"Bearer "+old.accessToken}})).status).toBe(401);
    await dialog.getByRole("button",{name:"关闭",exact:true}).click();await chat(page,"current login survives other browser revocation");
  }finally{await second.close();}
});

test("account security can revoke all other logins with confirmation while preserving the current one",async({page,browser})=>{
  const tenant="browser-revoke-all-others";await provision(tenant);await page.goto(origin);await login(page,tenant);await connected(page);
  const contexts=[];const tokens=[];
  try {
    for(let i=0;i<2;i++){const context=await browser.newContext();contexts.push(context);const other=await context.newPage();await other.goto(origin);const issued=other.waitForResponse(r=>r.url().endsWith("/api/login/password"));await login(other,tenant);tokens.push((await(await issued).json()).accessToken);await connected(other);}
    await page.locator("#account-security").click();const dialog=page.getByRole("dialog",{name:"账号安全"}),sessions=dialog.getByRole("region",{name:"登录会话"});await expect(sessions.locator("li")).toHaveCount(3);
    page.once("dialog",dialog=>dialog.dismiss());await sessions.getByRole("button",{name:"撤销其他所有登录",exact:true}).click();await expect(sessions.locator("li")).toHaveCount(3);
    page.once("dialog",dialog=>dialog.accept());const revoked=page.waitForResponse(r=>r.url().endsWith("/api/login/sessions/revoke-others"));await sessions.getByRole("button",{name:"撤销其他所有登录",exact:true}).click();expect((await(await revoked).json()).revoked).toBe(2);await expect(sessions.locator("li")).toHaveCount(1);
    for(const token of tokens)expect((await fetch(origin+"/api/identity",{headers:{Authorization:"Bearer "+token}})).status).toBe(401);
    await dialog.getByRole("button",{name:"关闭",exact:true}).click();await chat(page,"current login survives bulk revocation");
  }finally{await Promise.all(contexts.map(context=>context.close()));}
});

test("token capacity shows a safe retry message in a new tab while the existing login still works",async({page,context})=>{
  const tenant="browser-token-capacity";await provision(tenant);await page.goto(origin);const issued=page.waitForResponse(r=>r.url().endsWith("/api/login/password"));await login(page,tenant);const loginResult=await(await issued).json();await connected(page);
  const statuses=await page.evaluate(async login=>{const statuses=[];for(let i=0;i<3;i++){const response=await fetch("/api/login/token",{method:"POST",headers:{"Content-Type":"application/json","X-CSRF-Token":login.csrfToken},body:JSON.stringify({accountKey:login.accountKey})});statuses.push(response.status);}return statuses;},loginResult);expect(statuses).toEqual([200,200,200]);
  const blocked=await context.newPage();await blocked.goto(origin);await expect(blocked.locator("#account-login").getByRole("alert")).toHaveText("当前登录的有效凭据已达上限，请稍后重试或重新登录。");
  await chat(page,"existing credential survives token capacity rejection");await blocked.close();
});

for(const scope of ["member","organization"])test(`reenabling ${scope} requires a fresh login and preserves the accounts history`,async({page})=>{
  const tenant=`browser-lifecycle-${scope}`,account=await provision(tenant);await page.goto(origin);const issued=page.waitForResponse(r=>r.url().endsWith("/api/login/password"));await login(page,tenant);const old=await(await issued).json();await connected(page);await chat(page,"history before lifecycle disable");
  const path=scope==="member"?`/tenants/${tenant}/members/${account.userId}`:`/tenants/${tenant}/organization`,record=await admin(path);const disabled=await admin(path,"PUT",{...record,enabled:false});await admin(path,"PUT",{...disabled,enabled:true});
  expect((await fetch(origin+"/api/identity",{headers:{Authorization:"Bearer "+old.accessToken}})).status).toBe(401);
  await page.reload();await expect(page.locator("#login-tenant")).toBeVisible();await login(page,tenant);await connected(page);await expect(page.locator("#log")).toContainText("history before lifecycle disable");await chat(page,"fresh login after lifecycle enable");
});

test("account login limit preserves existing browsers and a revoked login frees a slot",async({page,browser})=>{
  const tenant="browser-session-capacity";await provision(tenant);await page.goto(origin);await login(page,tenant);await connected(page);const contexts=[];
  try {
    for(let i=0;i<2;i++){const context=await browser.newContext();contexts.push(context);const other=await context.newPage();await other.goto(origin);await login(other,tenant);await connected(other);}
    const blockedContext=await browser.newContext();contexts.push(blockedContext);const blocked=await blockedContext.newPage();await blocked.goto(origin);await login(blocked,tenant);await expect(blocked.locator("#account-login").getByRole("alert")).toHaveText("此账户的有效登录已达上限，请在已登录设备的账号安全中撤销其他登录，或联系管理员。");
    await expect(blocked.locator("#login-password")).toHaveValue("");await page.locator("#account-security").click();const dialog=page.getByRole("dialog",{name:"账号安全"});await expect(dialog.locator("[data-login-session]")).toHaveCount(3);await dialog.getByRole("button",{name:"撤销此登录"}).first().click();await expect(dialog.locator("[data-login-session]")).toHaveCount(2);await login(blocked,tenant);await connected(blocked);await dialog.getByRole("button",{name:"关闭",exact:true}).click();await chat(page,"original browser survives account login capacity");
  }finally{await Promise.all(contexts.map(context=>context.close()));}
});

test("platform invitation enrolls a password once without switching another logged-in account",async({page,context,browser})=>{
  const tenant="browser-platform-invitation";await provision(tenant);await page.goto(origin+"/admin/");await page.locator("#admin-login-key").fill(adminKey);await page.locator("#admin-login-submit").click();await page.locator("#admin-nav-accounts").click();await page.getByRole("button",{name:new RegExp(tenant)}).click();
  const creator=page.getByRole("region",{name:"邀请开户"});await creator.getByRole("button",{name:"邀请新账号",exact:true}).click();await creator.locator("[name=inviteLoginName]").fill("invited");await creator.locator("[name=inviteDisplayName]").fill("Invited user");await creator.getByRole("checkbox",{name:"邀请角色 member",exact:true}).check();await creator.getByRole("button",{name:"生成一次性邀请",exact:true}).click();const link=await creator.locator("[name=invitationLink]").inputValue();
  await page.goto(origin);await login(page,tenant);await connected(page);await chat(page,"alice history before accepting another invite");
  const invited=await context.newPage();await invited.goto(link);await expect(invited.locator("#invite-target")).toContainText("invited");expect(invited.url()).toBe(origin+"/invite.html");await invited.locator("#invite-password").fill(changedPassword);await invited.locator("#invite-confirm").fill(changedPassword);await invited.getByRole("button",{name:"接受邀请并设置密码",exact:true}).click();await expect(invited.locator("#invite-success")).toBeVisible();
  expect(await invited.evaluate(()=>JSON.stringify({local:{...localStorage},session:{...sessionStorage}}))).not.toContain(link.split("#")[1]);await expect(invited.locator("#invite-password")).toHaveValue("");expect(await invited.evaluate(async()=>{const response=await fetch("/api/login/session",{cache:"no-store"});return(await response.json()).displayName;})).toBe("alice");await expect(page.locator("#account-display-name")).toHaveText("alice");await chat(page,"alice remains logged in after invitation acceptance");
  const fresh=await browser.newContext();try{const user=await fresh.newPage();await user.goto(origin);await login(user,tenant,"invited",changedPassword);await connected(user);await chat(user,"self enrolled account can use assigned role");const replay=await fresh.newPage();await replay.goto(link);await expect(replay.locator("#invite-error")).toContainText("已使用");}finally{await fresh.close();}
});

test("delegated invitation is invalid after grant revocation and can be explicitly revoked and reissued",async({page,browser})=>{
  const tenant="browser-delegated-invitation",fixture=await accountDelegation(tenant,["accounts"]);await page.goto(origin);await login(page,tenant);await connected(page);let dialog=await accountTab(page);const creator=dialog.getByRole("region",{name:"邀请开户"});await creator.getByRole("button",{name:"邀请新账号",exact:true}).click();await creator.locator("[name=inviteLoginName]").fill("visitor");await creator.locator("[name=inviteDisplayName]").fill("Visitor");await creator.getByRole("checkbox",{name:"邀请角色 member",exact:true}).check();await creator.getByRole("button",{name:"生成一次性邀请",exact:true}).click();const old=await creator.locator("[name=invitationLink]").inputValue();
  const grantPath=fixture.root+`/administrators/${fixture.account.userId}`,grant=await admin(grantPath);const disabled=await admin(grantPath,"PUT",{...grant,enabled:false});const fresh=await browser.newContext();
  try {
    const user=await fresh.newPage();await user.goto(old);await expect(user.locator("#invite-error")).toContainText("授权已变更");await admin(grantPath,"PUT",{...disabled,enabled:true});await dialog.getByRole("button",{name:"关闭租户管理",exact:true}).click();dialog=await accountTab(page);await dialog.getByRole("button",{name:/Visitor · visitor/}).click();const actions=dialog.getByRole("region",{name:"账号邀请"});await expect(actions.getByRole("button",{name:"撤销邀请",exact:true})).toBeEnabled();await actions.getByRole("button",{name:"撤销邀请",exact:true}).click();await expect(dialog.getByRole("button",{name:"撤销邀请",exact:true})).toBeDisabled();await dialog.getByRole("button",{name:"重新生成邀请",exact:true}).click();const replacement=await dialog.locator("[name=invitationLink]").inputValue();expect(replacement).not.toBe(old);
    await user.goto(replacement);await expect(user.locator("#invite-form")).toBeVisible();await user.locator("#invite-password").fill(changedPassword);await user.locator("#invite-confirm").fill(changedPassword);await user.getByRole("button",{name:"接受邀请并设置密码",exact:true}).click();await expect(user.locator("#invite-success")).toBeVisible();await user.goto(origin);await login(user,tenant,"visitor",changedPassword);await connected(user);await chat(user,"delegated invitation stays within assigned role");
  }finally{await fresh.close();}
});

test("logout transport failure stays locked until server revocation retry succeeds",async({page})=>{
  const tenant="browser-logout";await provision(tenant);await page.goto(origin);
  const issued=page.waitForResponse(r=>r.url().endsWith("/api/login/password"));await login(page,tenant);const {accessToken}=await(await issued).json();await connected(page);
  let fail=true;await page.route("**/api/login/logout",route=>fail?route.abort("failed"):route.continue());
  await page.locator("#logout-account").click();await expect(page.locator("#retry-server-logout")).toBeVisible();await expect(page.locator("#log")).toHaveCount(0);
  expect((await fetch(origin+"/api/identity",{headers:{Authorization:"Bearer "+accessToken}})).status).toBe(200);
  fail=false;await page.locator("#retry-server-logout").click();await expect(page.locator("#login-tenant")).toBeVisible();
  expect((await fetch(origin+"/api/identity",{headers:{Authorization:"Bearer "+accessToken}})).status).toBe(401);
});

test("same-origin cookie changes never renew or restore another accounts history",async({page,context})=>{
  const tenant="browser-switch";await provision(tenant);await createAccount(tenant,"bob");await page.goto(origin);await login(page,tenant);await connected(page);await chat(page,"private alice conversation");
  const bob=await context.newPage();await bob.addInitScript(()=>sessionStorage.setItem("stream-agent-login-manual","1"));await bob.goto(origin);await login(bob,tenant,"bob");await connected(bob);await chat(bob,"private bob conversation");
  await page.reload();await expect(page.getByRole("alert")).toContainText("其他账户");await expect(page.locator("#log")).toHaveCount(0);
  await login(page,tenant);await connected(page);await expect(page.locator("#log")).toContainText("private alice conversation");await expect(page.locator("#log")).not.toContainText("private bob conversation");
  await bob.locator("#logout-account").click();await expect(bob.locator("#login-tenant")).toBeVisible();await chat(page,"alice remains active after bob logout");
  await bob.close();
});

test("short-lived credentials renew automatically for the same account",async({page})=>{
  const tenant="browser-renew";await provision(tenant);await page.goto(origin);
  const issued=page.waitForResponse(r=>r.url().endsWith("/api/login/password"));await login(page,tenant);const first=await(await issued).json();await connected(page);
  const identityUpdated=page.waitForResponse(r=>/\/api\/sessions\/[^/]+\/identity$/.test(r.url()) && r.request().method()==="POST",{timeout:35000});
  const renewed=await page.waitForResponse(r=>r.url().endsWith("/api/login/token") && r.request().method()==="POST",{timeout:35000});const fresh=await renewed.json();
  expect(fresh.accountKey).toBe(first.accountKey);expect(fresh.accessToken).not.toBe(first.accessToken);expect(fresh.expiresAt).toBeGreaterThan(first.expiresAt);
  const refreshed=await identityUpdated;expect(refreshed.status()).toBe(200);expect(refreshed.request().headers().authorization).toBe("Bearer "+fresh.accessToken);
  await expect.poll(()=>Date.now(),{timeout:15000}).toBeGreaterThan(first.expiresAt+200);
  await connected(page);await chat(page,"still active after original token expiry");
});

async function delegateFixture(tenant,grant=true){
  const account=await provision(tenant),root=`/tenants/${tenant}`;
  await admin(root+'/roles/administrator','PUT',{id:'administrator',revision:0,name:'Administrator business role',enabled:true,permissions:['runs:read','runs:execute','runs:cancel'],allowedAgents:['default'],updatedAt:0});
  const member=await admin(root+`/members/${account.userId}`);await admin(root+`/members/${account.userId}`,'PUT',{...member,roleIds:['administrator']});
  const ordinary=await createAccount(tenant,'bob');
  if(grant)await admin(root+`/administrators/${account.userId}`,'PUT',{userId:account.userId,revision:0,enabled:true,capabilities:['members','roles','audit'],permissions:['runs:read','runs:execute','runs:cancel'],allowedAgents:['default'],updatedAt:0});
  return {account,ordinary,root};
}
async function openTenantManagement(page){await page.locator('#open-tenant-admin').click();const dialog=page.getByRole('dialog',{name:'租户管理',exact:true});await expect(dialog).toBeVisible();return dialog;}

test('delegated audit pages recover from 503 and disappear after grant revocation',async({page})=>{
  const tenant='browser-audit-pages',{account,root}=await delegateFixture(tenant);
  let role={id:'audit-seed',revision:0,name:'Seed',enabled:true,permissions:['runs:read'],allowedAgents:['default'],updatedAt:0};
  for(let i=0;i<55;i++)role=await admin(root+'/roles/audit-seed','PUT',{...role,name:`Seed ${i}`});
  await page.goto(origin);await login(page,tenant);await connected(page);const dialog=await openTenantManagement(page);
  const firstResponse=page.waitForResponse(r=>new URL(r.url()).pathname==='/api/tenant-admin/audit');
  await dialog.getByRole('button',{name:'审计',exact:true}).click();const first=await(await firstResponse).json();
  expect(first.items).toHaveLength(50);expect(first.nextCursor).not.toBe('');
  await expect(dialog.locator('.tenant-admin-list article')).toHaveCount(50);
  const secondResponse=page.waitForResponse(r=>new URL(r.url()).pathname==='/api/tenant-admin/audit');
  await dialog.getByRole('button',{name:'下一页',exact:true}).click();const second=await(await secondResponse).json();
  expect(second.items.length).toBeGreaterThan(0);expect(second.hasMore).toBe(false);
  expect(second.items.some(row=>first.items.some(prior=>prior.auditId===row.auditId))).toBe(false);
  await expect(dialog.locator('.tenant-admin-list article')).toHaveCount(second.items.length);
  await page.route('**/api/tenant-admin/audit?**',route=>route.fulfill({status:503,json:{error:'database_unavailable'}}));
  await dialog.getByRole('button',{name:'刷新审计记录',exact:true}).click();
  await expect(dialog.getByRole('alert')).toContainText('服务暂时不可用');await expect(dialog.locator('.tenant-admin-list article')).toHaveCount(0);
  await expect(dialog.getByRole('button',{name:'刷新审计记录',exact:true})).toBeEnabled();
  await page.unroute('**/api/tenant-admin/audit?**');await dialog.getByRole('button',{name:'刷新审计记录',exact:true}).click();
  await expect(dialog.locator('.tenant-admin-list article')).toHaveCount(50);
  const grant=await admin(root+`/administrators/${account.userId}`);
  await admin(root+`/administrators/${account.userId}`,'PUT',{...grant,enabled:false});
  await dialog.getByRole('button',{name:'刷新审计记录',exact:true}).click();
  await expect(dialog.getByRole('alert')).toContainText('未获租户管理授权');
  await expect(dialog.getByRole('heading',{name:'组织管理审计',exact:true})).toHaveCount(0);
  await expect(dialog.locator('.tenant-admin-list article')).toHaveCount(0);
});

test('platform delegation and password identity manage bounded roles and members without an administrator cookie',async({page})=>{
  const tenant='browser-tenant-delegation',{account,ordinary,root}=await delegateFixture(tenant,false);
  await page.goto(origin+'/admin/');await page.locator('#admin-login-key').fill(adminKey);await page.locator('#admin-login-submit').click();await page.locator('#admin-nav-organization').click();await page.getByRole('button',{name:new RegExp(tenant)}).click();
  await page.locator('input[name=administratorUser]').fill(account.userId);await page.getByRole('button',{name:'读取管理员委派',exact:true}).click();
  await page.getByRole('checkbox',{name:'启用管理员委派',exact:true}).check();await page.getByRole('checkbox',{name:'维护普通成员',exact:true}).check();await page.getByRole('checkbox',{name:'维护普通角色',exact:true}).check();await page.getByRole('checkbox',{name:'查看组织管理审计',exact:true}).check();
  await page.getByRole('checkbox',{name:'委派权限 runs:read',exact:true}).check();await page.getByRole('checkbox',{name:'委派权限 runs:execute',exact:true}).check();await page.getByRole('checkbox',{name:'委派权限 runs:cancel',exact:true}).check();await page.getByRole('checkbox',{name:'委派 Agent default',exact:true}).check();await page.locator('#admin-delegation-save').click();await expect(page.getByText('管理员委派已保存。',{exact:true})).toBeVisible();
  await page.goto(origin);await login(page,tenant);await connected(page);const dialog=await openTenantManagement(page);await expect(dialog.getByRole('heading',{name:'组织成员',exact:true})).toBeVisible();
  await dialog.getByRole('button',{name:'角色',exact:true}).click();await dialog.locator('input[name=tenantRoleId]').fill('support');await dialog.locator('input[name=tenantRoleName]').fill('Support reader');await dialog.getByRole('checkbox',{name:'租户角色权限 runs:read',exact:true}).check();await dialog.getByRole('checkbox',{name:'租户角色 Agent default',exact:true}).check();await dialog.locator('#tenant-role-save').click();await expect(dialog.getByText('角色已保存。',{exact:true})).toBeVisible();
  await dialog.getByRole('button',{name:'成员',exact:true}).click();await dialog.getByRole('button',{name:new RegExp(ordinary.userId)}).click();await dialog.getByRole('checkbox',{name:'分配角色 member',exact:true}).uncheck();await dialog.getByRole('checkbox',{name:'分配角色 support',exact:true}).check();await dialog.locator('#tenant-member-save').click();await expect(dialog.getByText('成员已保存。',{exact:true})).toBeVisible();
  expect((await admin(root+`/members/${ordinary.userId}`)).roleIds).toEqual(['support']);
  await dialog.getByRole('button',{name:new RegExp(account.userId)}).click();await expect(dialog.locator('#tenant-member-save')).toBeDisabled();
  await dialog.getByRole('button',{name:'审计',exact:true}).click();await expect(dialog.getByText('delegated_change',{exact:true}).first()).toBeVisible();
  await dialog.getByRole('button',{name:'关闭租户管理',exact:true}).click();await chat(page,'tenant management preserves the conversation');
});

test('delegated member conflicts preserve drafts and revoked authority clears management content',async({page})=>{
  const tenant='browser-delegate-conflict',{account,ordinary,root}=await delegateFixture(tenant);await page.goto(origin);await login(page,tenant);await connected(page);const dialog=await openTenantManagement(page);
  await dialog.getByRole('button',{name:new RegExp(ordinary.userId)}).click();await dialog.locator('input[name=tenantMemberName]').fill('Unsaved local name');
  const current=await admin(root+`/members/${ordinary.userId}`);await admin(root+`/members/${ordinary.userId}`,'PUT',{...current,displayName:'Remote member name'});
  await dialog.locator('#tenant-member-save').click();await expect(dialog.getByRole('alert')).toContainText('配置已被其他管理员修改');await expect(dialog.locator('input[name=tenantMemberName]')).toHaveValue('Unsaved local name');
  await dialog.getByRole('button',{name:'重新加载成员',exact:true}).click();await expect(dialog.locator('input[name=tenantMemberName]')).toHaveValue('Remote member name');
  const grant=await admin(root+`/administrators/${account.userId}`);await admin(root+`/administrators/${account.userId}`,'PUT',{...grant,enabled:false});
  await dialog.getByRole('button',{name:'角色',exact:true}).click();await expect(dialog.getByRole('alert')).toContainText('当前登录未获租户管理授权');await expect(dialog.locator('#tenant-role-save')).toHaveCount(0);await expect(dialog.getByText('Remote member name',{exact:true})).toHaveCount(0);
  await dialog.getByRole('button',{name:'关闭租户管理',exact:true}).click();await chat(page,'delegation revocation leaves business authorization unchanged');
});

test('ordinary users cannot open management and mobile management remains within its viewport',async({page})=>{
  const tenant='browser-delegate-mobile',{account,ordinary}=await delegateFixture(tenant);await page.setViewportSize({width:390,height:844});await page.goto(origin);await login(page,tenant,'bob');await connected(page);
  await page.getByRole('button',{name:'打开导航',exact:true}).click();const denied=await openTenantManagement(page);await expect(denied.getByRole('alert')).toContainText('当前登录未获租户管理授权');await denied.getByRole('button',{name:'关闭租户管理',exact:true}).click();
  await page.locator('#logout-account').click();await expect(page.locator('#login-tenant')).toBeVisible();await login(page,tenant);await connected(page);await page.getByRole('button',{name:'打开导航',exact:true}).click();const dialog=await openTenantManagement(page);await expect(dialog.getByRole('heading',{name:'组织成员',exact:true})).toBeVisible();await dialog.getByRole('button',{name:new RegExp(ordinary.userId)}).click();
  expect(await dialog.evaluate(element=>element.scrollWidth<=element.clientWidth+1)).toBe(true);expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
  await dialog.getByRole('button',{name:'关闭租户管理',exact:true}).click();
});

async function accountDelegation(tenant,capabilities=['accounts','credentials']){
  const fixture=await delegateFixture(tenant);const path=fixture.root+`/administrators/${fixture.account.userId}`,grant=await admin(path);await admin(path,'PUT',{...grant,capabilities});return fixture;
}
async function accountTab(page){const dialog=await openTenantManagement(page);const tab=dialog.getByRole('button',{name:'账号',exact:true});await tab.click();await expect(dialog.getByRole('heading',{name:'登录账号',exact:true})).toBeVisible();return dialog;}
async function temporaryPassword(dialog,value){await dialog.locator('input[name=tenantAccountPassword]').fill(value);await dialog.locator('input[name=tenantAccountPasswordConfirm]').fill(value);}

test('delegated account creation and reset force password change and preserve an unsaved profile',async({page,browser})=>{
  const tenant='browser-delegated-accounts',{account,root}=await delegateFixture(tenant);const password='delegated browser temporary password 123',replacement='delegated browser replacement password 456';
  await page.goto(origin+'/admin/');await page.locator('#admin-login-key').fill(adminKey);await page.locator('#admin-login-submit').click();await page.locator('#admin-nav-organization').click();await page.getByRole('button',{name:new RegExp(tenant)}).click();await page.locator('input[name=administratorUser]').fill(account.userId);await page.getByRole('button',{name:'读取管理员委派',exact:true}).click();
  await expect(page.getByRole('checkbox',{name:'维护普通登录账号',exact:true})).not.toBeChecked();await expect(page.getByRole('checkbox',{name:'重置普通账号的已有密码',exact:true})).not.toBeChecked();await page.getByRole('checkbox',{name:'维护普通登录账号',exact:true}).check();await page.getByRole('checkbox',{name:'重置普通账号的已有密码',exact:true}).check();await page.locator('#admin-delegation-save').click();await expect(page.getByText('管理员委派已保存。',{exact:true})).toBeVisible();
  await page.goto(origin);await login(page,tenant);await connected(page);const dialog=await accountTab(page);await dialog.getByRole('button',{name:'新建账号',exact:true}).click();await dialog.locator('input[name=tenantAccountLogin]').fill('charlie');await dialog.locator('input[name=tenantAccountDisplayName]').fill('Charlie');await dialog.getByRole('checkbox',{name:'账号初始角色 member',exact:true}).check();await temporaryPassword(dialog,password);
  const created=page.waitForResponse(r=>r.url().endsWith('/api/tenant-admin/accounts')&&r.request().method()==='POST');await dialog.locator('#tenant-account-create').click();const response=await created;expect(response.status()).toBe(201);const ordinary=await response.json();expect(ordinary.passwordChangeRequired).toBe(true);await expect(dialog.getByRole('heading',{name:'账号：charlie',exact:true})).toBeVisible();await expect(dialog.locator('input[name=tenantAccountPassword]')).toHaveValue('');
  await dialog.locator('input[name=tenantAccountDisplayName]').fill('Unsaved profile draft');await temporaryPassword(dialog,replacement);await dialog.locator('#tenant-account-password').click();await expect(dialog.getByText('密码已重置，旧登录已撤销，下次密码登录必须改密。',{exact:true})).toBeVisible();await expect(dialog.locator('input[name=tenantAccountDisplayName]')).toHaveValue('Unsaved profile draft');await expect(dialog.locator('input[name=tenantAccountPassword]')).toHaveValue('');
  const stored=(await admin(root+'/accounts')).items.find(item=>item.userId===ordinary.userId);expect(stored.displayName).toBe('Charlie');expect(stored.passwordChangeRequired).toBe(true);
  await dialog.locator('#tenant-account-save').click();await expect(dialog.getByText('账号资料已保存。',{exact:true})).toBeVisible();expect((await admin(root+'/accounts')).items.find(item=>item.userId===ordinary.userId).displayName).toBe('Unsaved profile draft');
  const values=await page.evaluate(()=>JSON.stringify({local:{...localStorage},session:{...sessionStorage}}));expect(values).not.toContain(password);expect(values).not.toContain(replacement);
  const context=await browser.newContext();try{const user=await context.newPage();await user.goto(origin);await login(user,tenant,'charlie',replacement);await expect(user.getByRole('heading',{name:'首次登录：设置新密码',exact:true})).toBeVisible();await expect(user.locator('#text')).toHaveCount(0);}finally{await context.close();}
});

test('credentials-only delegation cannot maintain profiles or reset protected and passwordless users',async({page})=>{
  const tenant='browser-credentials-only',{account,ordinary,root}=await accountDelegation(tenant,['credentials']);
  await admin(root+'/accounts','POST',{loginName:'sso-only',displayName:'SSO only fixture',password:null,mustChangePassword:false,roleIds:['member']});
  await page.setViewportSize({width:390,height:844});await page.goto(origin);await login(page,tenant);await connected(page);await page.getByRole('button',{name:'打开导航',exact:true}).click();const dialog=await accountTab(page);await expect(dialog.getByRole('button',{name:'新建账号',exact:true})).toHaveCount(0);
  await dialog.getByRole('button',{name:'bob · bob',exact:true}).click();await expect(dialog.locator('#tenant-account-save')).toBeDisabled();await expect(dialog.locator('#tenant-account-password')).toBeEnabled();
  await dialog.getByRole('button',{name:'alice · alice',exact:true}).click();await expect(dialog.locator('#tenant-account-save')).toBeDisabled();await expect(dialog.locator('#tenant-account-password')).toHaveCount(0);
  await dialog.getByRole('button',{name:'SSO only fixture · sso-only',exact:true}).click();await expect(dialog.locator('#tenant-account-password')).toHaveCount(0);await expect(dialog.getByText('此账号没有本地密码；普通重置不可用。邀请开户账号可通过邀请初始化密码。',{exact:true})).toBeVisible();await expect(dialog.getByRole('button',{name:'重新生成邀请',exact:true})).toHaveCount(0);expect(await dialog.evaluate(element=>element.scrollWidth<=element.clientWidth+1)).toBe(true);
});

test('delegated account conflicts clear submitted secrets and retain the profile until explicit reload',async({page})=>{
  const tenant='browser-account-conflict',{ordinary,root}=await accountDelegation(tenant);await page.goto(origin);await login(page,tenant);await connected(page);const dialog=await accountTab(page);await dialog.getByRole('button',{name:'bob · bob',exact:true}).click();await dialog.locator('input[name=tenantAccountDisplayName]').fill('Local unsaved account');
  const current=(await admin(root+'/accounts')).items.find(item=>item.userId===ordinary.userId);await admin(root+`/accounts/${ordinary.userId}`,'PUT',{revision:current.revision,displayName:'Remote account profile',enabled:true});
  await temporaryPassword(dialog,'conflicting reset password value 123');await dialog.locator('#tenant-account-password').click();await expect(dialog.getByRole('alert')).toContainText('配置已被其他管理员修改');await expect(dialog.locator('input[name=tenantAccountPassword]')).toHaveValue('');await expect(dialog.locator('input[name=tenantAccountPasswordConfirm]')).toHaveValue('');await expect(dialog.locator('input[name=tenantAccountDisplayName]')).toHaveValue('Local unsaved account');
  await dialog.getByRole('button',{name:'重新加载账号',exact:true}).click();await expect(dialog.locator('input[name=tenantAccountDisplayName]')).toHaveValue('Remote account profile');
  await dialog.getByRole('checkbox',{name:'普通账号可用',exact:true}).uncheck();await dialog.locator('#tenant-account-save').click();await expect(dialog.getByText('账号资料已保存。',{exact:true})).toBeVisible();expect((await admin(root+'/accounts')).items.find(item=>item.userId===ordinary.userId).enabled).toBe(false);
});

test('knowledge delegation exposes only bounded libraries and supports document creation and deletion',async({page})=>{
  const tenant='browser-shared-delegation',{account,ordinary,root}=await delegateFixture(tenant);
  const original=await admin('/agents/default'),outside=tenant+'-outside';await admin('/agents','POST',{...original,id:outside,revision:0,name:'Outside scope'});
  await admin(root+'/knowledge/wide','PUT',{id:'wide',revision:0,name:'Hidden wide library',enabled:true,readUsers:[ordinary.userId],readRoles:[],allowedAgents:['default',outside],updatedAt:0});
  await page.goto(origin+'/admin/');await page.locator('#admin-login-key').fill(adminKey);await page.locator('#admin-login-submit').click();await page.locator('#admin-nav-organization').click();await page.getByRole('button',{name:new RegExp(tenant)}).click();await page.locator('input[name=administratorUser]').fill(account.userId);await page.getByRole('button',{name:'读取管理员委派',exact:true}).click();
  const capability=page.getByRole('checkbox',{name:'维护范围内共享知识库',exact:true});await expect(capability).not.toBeChecked();await capability.check();await page.locator('#admin-delegation-save').click();await expect(page.getByText('管理员委派已保存。',{exact:true})).toBeVisible();
  await page.goto(origin);await login(page,tenant);await connected(page);const dialog=await openTenantManagement(page);await dialog.getByRole('button',{name:'知识库',exact:true}).click();const panel=dialog.getByRole('region',{name:'共享知识库'});
  await expect(panel.getByRole('option',{name:/Hidden wide library/})).toHaveCount(0);await expect(panel.getByRole('checkbox',{name:`知识库 Agent ${outside}`,exact:true})).toHaveCount(0);
  await panel.locator('input[name=libraryId]').fill('team');await panel.locator('input[name=libraryName]').fill('团队共享手册');await panel.locator('textarea[name=libraryReaders]').fill(ordinary.userId);await panel.getByRole('checkbox',{name:'知识库读者角色 member',exact:true}).check();await panel.getByRole('checkbox',{name:'知识库 Agent default',exact:true}).check();await panel.getByRole('button',{name:'保存知识库',exact:true}).click();
  await expect(panel.getByLabel('选择知识库')).toHaveValue('team');await expect(panel.locator('input[name=libraryId]')).toHaveAttribute('readonly','');
  await panel.locator('input[name=sharedDocumentTitle]').fill('Orchid manual');await panel.locator('textarea[name=sharedDocumentContent]').fill('orchid delegated reference');
  const created=page.waitForResponse(r=>r.url().endsWith('/api/tenant-admin/knowledge/team/documents')&&r.request().method()==='POST');await panel.getByRole('button',{name:'添加共享文档',exact:true}).click();expect((await created).status()).toBe(201);await expect(panel.getByRole('button',{name:'删除共享文档 Orchid manual',exact:true})).toBeVisible();
  await page.screenshot({path:test.info().outputPath('delegated-knowledge-desktop.png'),fullPage:true});
  await panel.getByRole('button',{name:'删除共享文档 Orchid manual',exact:true}).scrollIntoViewIfNeeded();await page.screenshot({path:test.info().outputPath('delegated-knowledge-desktop-documents.png'),fullPage:true});
  await page.setViewportSize({width:390,height:844});expect(await dialog.evaluate(element=>element.scrollWidth<=element.clientWidth+1)).toBe(true);await page.screenshot({path:test.info().outputPath('delegated-knowledge-mobile.png'),fullPage:true});await panel.getByRole('button',{name:'删除共享文档 Orchid manual',exact:true}).scrollIntoViewIfNeeded();await page.screenshot({path:test.info().outputPath('delegated-knowledge-mobile-documents.png'),fullPage:true});
  const deleted=page.waitForResponse(r=>r.url().includes('/api/tenant-admin/knowledge/team/documents/')&&r.request().method()==='DELETE');await panel.getByRole('button',{name:'删除共享文档 Orchid manual',exact:true}).click();expect((await deleted).status()).toBe(200);await expect(panel.getByRole('button',{name:'删除共享文档 Orchid manual',exact:true})).toHaveCount(0);
  const stored=(await admin(root+'/knowledge')).items.find(library=>library.id==='team');expect(stored.readUsers).toEqual([ordinary.userId]);expect(stored.allowedAgents).toEqual(['default']);expect(stored.revision).toBe(3);
});

test('knowledge conflicts retain drafts while revoked delegation removes the whole resource editor',async({page})=>{
  const tenant='browser-shared-revocation',{account,ordinary,root}=await accountDelegation(tenant,['knowledge']);
  await admin(root+'/knowledge/team','PUT',{id:'team',revision:0,name:'Original library',enabled:true,readUsers:[ordinary.userId],readRoles:[],allowedAgents:['default'],updatedAt:0});
  await page.goto(origin);await login(page,tenant);await connected(page);const dialog=await openTenantManagement(page);await expect(dialog.getByRole('button',{name:'成员',exact:true})).toHaveCount(0);const panel=dialog.getByRole('region',{name:'共享知识库'});await panel.getByLabel('选择知识库').selectOption('team');await expect(panel.locator('input[name=libraryName]')).toHaveValue('Original library');
  const current=(await admin(root+'/knowledge')).items.find(library=>library.id==='team');await admin(root+'/knowledge/team','PUT',{...current,name:'Remote library'});await panel.locator('input[name=libraryName]').fill('Unsaved local library');await panel.getByRole('button',{name:'保存知识库',exact:true}).click();await expect(panel.getByRole('alert')).toContainText('配置已被其他管理员修改');await expect(panel.locator('input[name=libraryName]')).toHaveValue('Unsaved local library');
  await panel.getByRole('button',{name:'重新加载知识库',exact:true}).click();await expect(panel.locator('input[name=libraryName]')).toHaveValue('Remote library');
  const path=root+`/administrators/${account.userId}`,grant=await admin(path);await admin(path,'PUT',{...grant,enabled:false});
  await panel.locator('input[name=sharedDocumentTitle]').fill('Revoked document');await panel.locator('textarea[name=sharedDocumentContent]').fill('must not be written');await panel.getByRole('button',{name:'添加共享文档',exact:true}).click();await expect(dialog.getByRole('alert')).toContainText('当前登录未获租户管理授权');await expect(dialog.locator('input[name=libraryName]')).toHaveCount(0);expect((await admin(root+'/knowledge/team/documents')).items).toHaveLength(0);
});

test("restoring a cached mobile page reauthenticates and reconnects without replaying completed input",async({page})=>{
  const tenant="browser-bfcache";await provision(tenant);await page.goto(origin);await login(page,tenant);await connected(page);
  await chat(page,"durable message before navigation");
  const runs=await page.locator('[data-run-id]').count();
  await page.evaluate(()=>{
    window.dispatchEvent(new PageTransitionEvent('pagehide',{persisted:true}));
    window.dispatchEvent(new PageTransitionEvent('pageshow',{persisted:true}));
  });
  await connected(page);
  await expect(page.locator('[data-run-id]')).toHaveCount(runs);
  await expect(page.locator('#pending')).toContainText('本地未确认命令 0');
  await chat(page,"new message after cached navigation");
  await expect(page.locator('[data-run-id]')).toHaveCount(runs+1);
});

test('valid browser login restores silently and expired login opens the form',async({page})=>{
  const tenant='browser-silent-restore';await provision(tenant);await createAccount(tenant,'silent-restore-user');await page.goto(origin);
  await page.locator('#login-name').fill('silent-restore-user');await page.locator('#login-password').fill(initialPassword);await page.locator('#account-login-submit').click();await connected(page);
  let release,seen;const held=new Promise(resolve=>release=resolve),requested=new Promise(resolve=>seen=resolve);
  await page.route('**/api/login/session',async route=>{const response=await route.fetch();seen();await held;await route.fulfill({response});});
  try {
    await page.reload({waitUntil:'domcontentloaded'});await requested;
    await expect(page.getByRole('status').filter({hasText:'正在恢复工作空间'})).toBeVisible();
    await expect(page.locator('#account-login')).not.toBeVisible();await expect(page.getByRole('heading',{name:'验证身份，继续对话。'})).not.toBeVisible();
  }finally{release();}
  await connected(page);await page.unroute('**/api/login/session');
  await page.context().clearCookies();await page.reload();await expect(page.locator('#account-login')).toBeVisible();await expect(page.locator('#login-name')).toBeEnabled();
});
