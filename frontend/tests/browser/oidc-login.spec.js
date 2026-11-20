import {accountAction,adminSettings,selectAdminTenant} from "./browser-controls.js";
import { test, expect } from "@playwright/test";
import { spawn } from "node:child_process";
import { generateKeyPairSync, sign, createHash, randomUUID } from "node:crypto";
import { mkdtempSync, openSync, closeSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { once } from "node:events";
import http from "node:http";
import net from "node:net";

let provider, application, origin, issuer, admin;
const adminKey="oidc-browser-admin-bootstrap-key-at-least-32-bytes", clientSecret="oidc-browser-confidential-client-secret";
const codes=new Map();let exchanges=0,tokenStatus=0,keyStatus=0,tokenGate=null;
const {privateKey,publicKey}=generateKeyPairSync("rsa",{modulusLength:2048});const jwk={...publicKey.export({format:"jwk"}),kid:"browser-key",use:"sig",alg:"RS256"};
async function unusedPort(){const socket=net.createServer();await new Promise(resolve=>socket.listen(0,"127.0.0.1",resolve));const port=socket.address().port;await new Promise(resolve=>socket.close(resolve));return port;}
const escaped=value=>value.replaceAll("&","&amp;").replaceAll('"',"&quot;").replaceAll("<","&lt;");
test.beforeEach(async()=>{
  codes.clear();exchanges=0;tokenStatus=0;keyStatus=0;tokenGate=null;
  const port=await unusedPort();origin=`http://127.0.0.1:${port}`;
  provider=http.createServer(async(req,res)=>{
    const url=new URL(req.url,issuer),p=url.searchParams;
    if(url.pathname==="/jwks"){if(keyStatus){res.writeHead(keyStatus);res.end("private key service failure");return;}res.setHeader("Content-Type","application/json");res.end(JSON.stringify({keys:[jwk]}));return;}
    if(url.pathname==="/authorize"){
      if(p.get("client_id")!=="browser-client" || p.get("redirect_uri")!==origin+"/api/login/oidc/callback" || p.get("response_type")!=="code" || p.get("code_challenge_method")!=="S256"){res.writeHead(400);res.end();return;}
      const hidden=[...p].map(([k,v])=>`<input type="hidden" name="${escaped(k)}" value="${escaped(v)}">`).join("");
      res.setHeader("Content-Type","text/html; charset=utf-8");res.end(`<h1>企业身份源测试登录</h1><form action="/signin">${hidden}<button name="subject" value="idp-alice">Alice 企业账号</button><button name="subject" value="idp-bob">Bob 企业账号</button><button name="subject" value="unbound-person">同邮箱未绑定账号</button><button name="subject" value="deny">拒绝授权</button></form>`);return;
    }
    if(url.pathname==="/signin"){
      const callback=new URL(p.get("redirect_uri"));callback.searchParams.set("state",p.get("state"));
      if(p.get("subject")==="deny"){callback.searchParams.set("error","access_denied");callback.searchParams.set("error_description","private provider message");}
      else {const code=randomUUID();codes.set(code,Object.fromEntries(p));callback.searchParams.set("code",code);callback.searchParams.set("iss",issuer);}
      res.writeHead(303,{Location:callback.href});res.end();return;
    }
    if(url.pathname==="/token"){
      if(tokenStatus){res.writeHead(tokenStatus);res.end("private identity provider failure");return;}
      exchanges++;const chunks=[];for await(const chunk of req)chunks.push(chunk);const form=new URLSearchParams(Buffer.concat(chunks).toString());const grant=codes.get(form.get("code"));codes.delete(form.get("code"));
      const challenge=createHash("sha256").update(form.get("code_verifier")||"").digest("base64url");
      if(!grant || grant.code_challenge!==challenge || form.get("redirect_uri")!==grant.redirect_uri || req.headers.authorization!=="Basic "+Buffer.from("browser-client:"+clientSecret).toString("base64")){res.writeHead(400);res.end('{}');return;}
      const gate=tokenGate;if(gate){gate.enter();await gate.release;}
      const header=Buffer.from(JSON.stringify({alg:"RS256",kid:jwk.kid,typ:"JWT"})).toString("base64url"),payload=Buffer.from(JSON.stringify({iss:issuer,aud:"browser-client",sub:grant.subject,email:"alice@example.test",iat:Math.floor(Date.now()/1000),exp:Math.floor(Date.now()/1000)+120,nonce:grant.nonce})).toString("base64url");
      const data=header+"."+payload,idToken=data+"."+sign("RSA-SHA256",Buffer.from(data),privateKey).toString("base64url");
      res.setHeader("Content-Type","application/json");res.end(JSON.stringify({id_token:idToken,access_token:"upstream-access-never-sent-to-browser",token_type:"Bearer"}));return;
    }
    res.writeHead(404);res.end();
  });await new Promise(resolve=>provider.listen(0,"127.0.0.1",resolve));issuer=`http://127.0.0.1:${provider.address().port}`;
  const directory=mkdtempSync(join(tmpdir(),"stream-agent-oidc-")),fd=openSync(join(directory,"server.log"),"a");
  application=spawn(process.env.JAVA_HOME?join(process.env.JAVA_HOME,"bin/java"):"java",[
    "-jar",(process.env.AGENT_TEST_JAR || "target/stream-agent-0.1.0-SNAPSHOT.jar"),`--server.port=${port}`,"--agent.grpc.port=0","--agent.models.mode=fake","--agent.models.tts-enabled=false","--agent.kafka.enabled=false","--agent.redis.enabled=false",
    "--agent.auth.enabled=true","--agent.auth.jwt-secret=","--agent.auth.issuer=","--agent.auth.audience=","--agent.auth.jwk-set-uri=",
    "--agent.login.enabled=true","--agent.login.cookie-secure=false",`--agent.login.public-origin=${origin}`,"--agent.login.max-active-sessions=2",
    "--agent.oidc.backchannel-logout-enabled=true","--agent.oidc.enabled=true",`--agent.oidc.issuer=${issuer}`,`--agent.oidc.authorization-uri=${issuer}/authorize`,`--agent.oidc.token-uri=${issuer}/token`,`--agent.oidc.jwk-set-uri=${issuer}/jwks`,"--agent.oidc.client-id=browser-client",`--agent.oidc.client-secret=${clientSecret}`,
    "--agent.admin.console-enabled=true",`--agent.admin.key=${adminKey}`,"--agent.admin.cookie-secure=false",`--agent.admin.public-origin=${origin}`,
    `--spring.datasource.url=jdbc:h2:file:${join(directory,"database")};MODE=MySQL;WRITE_DELAY=0;MAX_COMPACT_TIME=60000;DB_CLOSE_ON_EXIT=FALSE`,
  ],{stdio:["ignore",fd,fd]});closeSync(fd);
  await expect.poll(async()=>{try{return(await fetch(origin+"/api/config")).status;}catch{return 0;}},{timeout:25000,message:`see ${directory}/server.log`}).toBe(200);
  const response=await fetch(origin+"/api/admin/console/login",{method:"POST",headers:{Origin:origin,"Content-Type":"application/json"},body:JSON.stringify({key:adminKey})});expect(response.status).toBe(200);
  const session=await response.json(),cookie=response.headers.get("set-cookie").split(";")[0];
  admin=async(path,method="GET",body)=>{const r=await fetch(origin+"/api/admin/console"+path,{method,headers:{Origin:origin,Cookie:cookie,"X-CSRF-Token":session.csrfToken,"Content-Type":"application/json"},...(body?{body:JSON.stringify(body)}:{})});expect(r.status,await r.clone().text()).toBeLessThan(300);return r.json();};
});
test.afterEach(async({context})=>{await context.close();if(application?.exitCode===null){const exited=once(application,"exit");application.kill("SIGTERM");await exited;}if(provider){provider.closeAllConnections();await new Promise(resolve=>provider.close(resolve));}});
async function provision(tenant,bind=true){
  await admin(`/tenants/${tenant}/organization`,"PUT",{tenantId:tenant,revision:0,name:tenant,managed:true,enabled:true,updatedAt:0});
  await admin(`/tenants/${tenant}/roles/member`,"PUT",{id:"member",revision:0,name:"Member",enabled:true,permissions:["runs:read","runs:execute","runs:cancel"],allowedAgents:["default"],updatedAt:0});
  const account=await admin(`/tenants/${tenant}/accounts`,"POST",{loginName:"alice",displayName:"Alice",password:"browser dual identity password 123",mustChangePassword:false,roleIds:["member"]});
  if(bind)await admin(`/tenants/${tenant}/accounts/${account.userId}/oidc`,"PUT",{subject:"idp-alice",revision:account.revision});return account;
}
async function sso(page,tenant,button="Alice 企业账号"){
  await page.goto(origin);await expect(page.locator("#login-tenant")).toBeVisible();await page.locator("#login-tenant").fill(tenant);await page.locator("#oidc-login").click();
  await expect(page.getByRole("heading",{name:"企业身份源测试登录"})).toBeVisible();await page.getByRole("button",{name:button,exact:true}).click();
}
async function connected(page){await expect(page.locator("#status")).toContainText("已连接");}
async function chat(page,text){await page.locator("#text").fill(text);await page.locator("#send").click();await expect(page.locator("[data-run-id]").last()).toHaveAttribute("data-run-status","COMPLETED");}

test("temporary enterprise public key failure requires a fresh SSO after service recovery",async({page})=>{
  const tenant="oidc-browser-key-unavailable";await provision(tenant);keyStatus=503;
  try{
    await sso(page,tenant);await expect(page.locator("#account-login").getByRole("alert")).toHaveText("企业登录服务暂时不可用，请稍后重新发起登录。");
    expect(page.url()).toBe(origin+"/");await expect(page.locator("body")).not.toContainText("private key service failure");
  }finally{keyStatus=0;}
  await page.locator("#login-tenant").fill(tenant);await page.locator("#oidc-login").click();await page.getByRole("button",{name:"Alice 企业账号",exact:true}).click();await connected(page);await chat(page,"fresh SSO after key service recovery");
});

test("temporary enterprise token failure shows recovery guidance and a fresh SSO succeeds",async({page})=>{
  const tenant="oidc-browser-unavailable";await provision(tenant);tokenStatus=503;
  try{
    await sso(page,tenant);await expect(page.locator("#account-login").getByRole("alert")).toHaveText("企业登录服务暂时不可用，请稍后重新发起登录。");
    expect(page.url()).toBe(origin+"/");await expect(page.locator("body")).not.toContainText("private identity provider failure");
  }finally{tokenStatus=0;}
  await page.locator("#login-tenant").fill(tenant);await page.locator("#oidc-login").click();await page.getByRole("button",{name:"Alice 企业账号",exact:true}).click();await connected(page);await chat(page,"fresh SSO after provider recovery");
});

test("SSO capacity failure shows the account login limit without disturbing existing sessions",async({page,browser})=>{
  const tenant="oidc-browser-capacity";await provision(tenant);const contexts=[];
  try {
    for(let i=0;i<2;i++){const context=await browser.newContext();contexts.push(context);const other=await context.newPage();await sso(other,tenant);await connected(other);}
    await sso(page,tenant);await expect(page.locator("#account-login").getByRole("alert")).toHaveText("此账户的有效登录已达上限，请在已登录设备的账号安全中撤销其他登录，或联系管理员。");expect(page.url()).toBe(origin+"/");
    await chat(contexts[0].pages()[0],"existing SSO survives capacity rejection");
  }finally{await Promise.all(contexts.map(context=>context.close()));}
});

test("real admin binding, enterprise redirect and password login share the same isolated account",async({page})=>{
  const tenant="oidc-browser-dual",account=await provision(tenant,false);const errors=[];page.on("pageerror",e=>errors.push(e.message));
  await page.goto(origin+"/admin/");await page.locator("#admin-login-key").fill(adminKey);await page.locator("#admin-login-submit").click();await adminSettings(page,"#admin-nav-accounts");await selectAdminTenant(page,tenant);
  await page.getByRole("button",{name:/Alice · alice/}).click();await page.locator("input[name=accountDisplayName]").fill("Unsaved account profile");await page.locator("input[name=oidcSubject]").fill("idp-alice");await page.locator("#admin-oidc-binding-save").click();await expect(page.getByText("企业身份绑定已保存，旧登录已撤销。",{exact:true})).toBeVisible();
  await expect(page.locator("input[name=accountDisplayName]")).toHaveValue("Unsaved account profile");
  await admin(`/tenants/${tenant}/administrators/${account.userId}`,"PUT",{userId:account.userId,revision:0,enabled:true,capabilities:["members","knowledge"],permissions:["runs:read"],allowedAgents:["default"],updatedAt:0});
  await sso(page,tenant);await connected(page);expect(page.url()).toBe(origin+"/");await chat(page,"shared SSO and password history");
  await accountAction(page,"#open-tenant-admin");await expect(page.getByRole("dialog",{name:"组织协作",exact:true}).getByRole("heading",{name:"组织成员",exact:true})).toBeVisible();await page.getByRole("button",{name:"关闭组织协作",exact:true}).click();
  const knowledge=await (async()=>{await accountAction(page,"#open-tenant-admin");const dialog=page.getByRole("dialog",{name:"组织协作",exact:true});await dialog.getByRole("button",{name:"知识库",exact:true}).click();return dialog.getByRole("region",{name:"共享知识库"});})();
  await knowledge.locator("input[name=libraryId]").fill("sso-team");await knowledge.locator("input[name=libraryName]").fill("SSO shared library");await knowledge.getByRole("checkbox",{name:"知识库 Agent default",exact:true}).check();await knowledge.getByRole("button",{name:"保存知识库",exact:true}).click();await expect(knowledge.getByLabel("选择知识库")).toHaveValue("sso-team");await page.getByRole("button",{name:"关闭组织协作",exact:true}).click();
  const key=await page.locator("[data-account-key]").getAttribute("data-account-key");expect(key).toBe(createHash("sha256").update(tenant+"\0"+account.userId).digest("hex"));
  await page.reload();await connected(page);await expect(page.locator("#log")).toContainText("shared SSO and password history");
  const stored=await page.evaluate(()=>JSON.stringify({local:{...localStorage},session:{...sessionStorage},url:location.href}));expect(stored).not.toContain("upstream-access-never-sent-to-browser");expect(stored).not.toContain(clientSecret);
  await accountAction(page,"#logout-account");await expect(page.locator("#login-tenant")).toBeVisible();
  await page.locator("#login-tenant").fill(tenant);await page.locator("#login-name").fill("alice");await page.locator("#login-password").fill("browser dual identity password 123");await page.locator("#account-login-submit").click();await connected(page);await expect(page.locator("#log")).toContainText("shared SSO and password history");await accountAction(page,"#open-tenant-admin");await expect(page.getByRole("dialog",{name:"组织协作",exact:true}).getByRole("heading",{name:"组织成员",exact:true})).toBeVisible();await page.getByRole("button",{name:"关闭组织协作",exact:true}).click();await accountAction(page,"#open-tenant-admin");const passwordKnowledge=page.getByRole("dialog",{name:"组织协作",exact:true});await passwordKnowledge.getByRole("button",{name:"知识库",exact:true}).click();await expect(passwordKnowledge.getByRole("option",{name:/SSO shared library/})).toHaveCount(1);await page.getByRole("button",{name:"关闭组织协作",exact:true}).click();expect(errors).toEqual([]);
});

test("same-email unbound subjects and provider denial show safe errors without enrolling an account",async({page})=>{
  const tenant="oidc-browser-denied";await provision(tenant);await sso(page,tenant,"同邮箱未绑定账号");
  await expect(page.getByRole("alert")).toContainText("企业登录未完成");await expect(page.locator("#log")).toHaveCount(0);expect(page.url()).toBe(origin+"/");
  expect((await admin(`/tenants/${tenant}/accounts`)).items).toHaveLength(1);
  const before=exchanges;await page.locator("#login-tenant").fill(tenant);await page.locator("#oidc-login").click();await page.getByRole("button",{name:"拒绝授权",exact:true}).click();
  await expect(page.getByRole("alert")).toContainText("企业登录未完成");expect(await page.locator("body").innerText()).not.toContain("private provider message");expect(exchanges).toBe(before);
});

test("binding removal revokes SSO access and an unowned callback cannot create a login",async({page,context})=>{
  const tenant="oidc-browser-revoke",account=await provision(tenant);await sso(page,tenant);await connected(page);await chat(page,"before identity unlink");
  const binding=await admin(`/tenants/${tenant}/accounts/${account.userId}/oidc`);await admin(`/tenants/${tenant}/accounts/${account.userId}/oidc`,"PUT",{revision:binding.revision,subject:""});
  await page.reload();await expect(page.locator("#login-tenant")).toBeVisible();await expect(page.locator("#log")).toHaveCount(0);
  const response=await fetch(origin+"/api/login/oidc/start",{method:"POST",headers:{Origin:origin,"Content-Type":"application/json"},body:JSON.stringify({tenant})});expect(response.status).toBe(200);
  const start=await response.json(),state=new URL(start.authorizationUrl).searchParams.get("state"),before=exchanges;
  await context.clearCookies();await page.goto(origin+`/api/login/oidc/callback?state=${state}&code=stolen-code`);
  await expect(page.getByRole("alert")).toContainText("企业登录未完成");expect(exchanges).toBe(before);expect((await context.cookies()).some(cookie=>cookie.name==="stream_user_login")).toBe(false);
  const noOrigin=await fetch(origin+"/api/login/oidc/start",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({tenant})});expect(noOrigin.status).toBe(403);
});

test("restoring Alice cannot silently switch to Bob through an enterprise callback",async({page,context})=>{
  const tenant="oidc-browser-owner";await provision(tenant);
  const bob=await admin(`/tenants/${tenant}/accounts`,"POST",{loginName:"bob",displayName:"Bob",password:null,roleIds:["member"]});
  await admin(`/tenants/${tenant}/accounts/${bob.userId}/oidc`,"PUT",{revision:bob.revision,subject:"idp-bob"});
  await sso(page,tenant);await connected(page);await chat(page,"Alice private SSO history");
  await context.clearCookies();await sso(page,tenant,"Bob 企业账号");
  await expect(page.getByRole("alert")).toContainText("企业登录未完成");await expect(page.locator("#log")).toHaveCount(0);
  await page.getByRole("button",{name:"使用其他账户登录",exact:true}).click();
  await sso(page,tenant,"Bob 企业账号");await connected(page);await expect(page.locator("#log")).not.toContainText("Alice private SSO history");
  const expected=createHash("sha256").update(tenant+"\0"+bob.userId).digest("hex");await expect(page.locator("[data-account-key]")).toHaveAttribute("data-account-key",expected);
});


test("signed backchannel logout revokes SSO without origin or cookies and preserves password sessions",async({page})=>{
  const tenant="oidc-browser-backchannel";await provision(tenant);await sso(page,tenant);await connected(page);await chat(page,"before provider logout");
  const password=await fetch(origin+"/api/login/password",{method:"POST",headers:{Origin:origin,"Content-Type":"application/json"},body:JSON.stringify({tenant,loginName:"alice",password:"browser dual identity password 123"})});expect(password.status).toBe(200);const local=await password.json();
  const encode=value=>Buffer.from(JSON.stringify(value)).toString("base64url"),now=Math.floor(Date.now()/1000);
  const data=encode({alg:"RS256",kid:"browser-key",typ:"logout+jwt"})+"."+encode({iss:issuer,aud:"browser-client",iat:now-5,exp:now+120,jti:randomUUID(),sub:"idp-alice",events:{"http://schemas.openid.net/event/backchannel-logout":{}}});
  const token=data+"."+sign("RSA-SHA256",Buffer.from(data),privateKey).toString("base64url");
  const deliver=body=>fetch(origin+"/api/login/oidc/backchannel-logout",{method:"POST",headers:{"Content-Type":"application/x-www-form-urlencoded"},body});
  expect((await deliver(new URLSearchParams({logout_token:"invalid"}))).status).toBe(400);
  const duplicate=new URLSearchParams();duplicate.append("logout_token",token);duplicate.append("logout_token",token);expect((await deliver(duplicate)).status).toBe(400);
  const response=await deliver(new URLSearchParams({logout_token:token}));expect(response.status).toBe(200);expect(response.headers.get("cache-control")).toBe("no-store");expect(response.headers.get("set-cookie")).toBeNull();
  await page.reload();await expect(page.locator("#login-tenant")).toBeVisible();await expect(page.locator("#log")).toHaveCount(0);
  expect((await fetch(origin+"/api/identity",{headers:{Authorization:"Bearer "+local.accessToken}})).status).toBe(200);
  await page.locator("#login-tenant").fill(tenant);await page.locator("#oidc-login").click();await page.getByRole("button",{name:"Alice 企业账号",exact:true}).click();await connected(page);
  expect((await deliver(new URLSearchParams({logout_token:token}))).status).toBe(200);await chat(page,"duplicate provider logout preserves fresh SSO");
  const metrics=await fetch(origin+"/actuator/prometheus");expect(metrics.status).toBe(200);const text=await metrics.text();
  const outcomes={};for(const line of text.split("\n"))if(line.startsWith("agent_operations_total{") && line.includes('operation="agent.oidc.backchannel.logout"')){
    const outcome=line.match(/outcome="([^"]+)"/)[1];outcomes[outcome]=Number(line.trim().split(/\s+/).at(-1));
  }
  expect(outcomes).toEqual({accepted:1,duplicate:1,invalid:2});expect(text).not.toContain(token);

});


test("an SSO already exchanging its code cannot survive account disable and reenable",async({page})=>{
  const tenant="oidc-browser-lifecycle-epoch",account=await provision(tenant);let entered=false,release;
  tokenGate={enter:()=>{entered=true;},release:new Promise(resolve=>{release=resolve;})};const navigation=sso(page,tenant);
  try{
    await expect.poll(()=>entered,{timeout:5000}).toBe(true);
    const current=(await admin(`/tenants/${tenant}/accounts`)).items.find(item=>item.userId===account.userId);
    const disabled=await admin(`/tenants/${tenant}/accounts/${account.userId}`,"PUT",{revision:current.revision,displayName:current.displayName,enabled:false});
    await admin(`/tenants/${tenant}/accounts/${account.userId}`,"PUT",{revision:disabled.revision,displayName:current.displayName,enabled:true});
  }finally{release();tokenGate=null;await navigation;}
  await expect(page.locator("#account-login").getByRole("alert")).toContainText("企业登录未完成");await expect(page.locator("#log")).toHaveCount(0);
  await page.locator("#login-tenant").fill(tenant);await page.locator("#oidc-login").click();await page.getByRole("button",{name:"Alice 企业账号",exact:true}).click();await connected(page);await chat(page,"fresh SSO after identity state changes");
});
