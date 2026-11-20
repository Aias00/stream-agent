import {setChecked} from '../arco-select.mjs';
import test from "node:test";
import assert from "node:assert/strict";
import { fileURLToPath } from "node:url";
import { createServer } from "vite";
import react from "@vitejs/plugin-react";
import { chromium, expect } from "@playwright/test";

async function withPanel(run) {
  const root=fileURLToPath(new URL("../../",import.meta.url));
  const fixture={name:"business-tenants-admin-fixture",configureServer(server){server.middlewares.use(async(request,response,next)=>{
    if(request.url!=="/fixture.html")return next();
    const html=await server.transformIndexHtml("/fixture.html",`<!doctype html><div id="root"></div><script type="module">
      import React,{useState} from "react";
      import {createRoot} from "react-dom/client";
      import {BusinessTenantsAdmin} from "/src/BusinessTenantsAdmin.tsx";
      import {AdminApiError} from "/src/admin-api.ts";
      const clone=value=>JSON.parse(JSON.stringify(value));
      const client=id=>({id,name:id==="alpha"?"Alpha":"Beta",enabled:true});
      const policy=clientId=>({clientId,enabled:false,required:false,revision:0,tenant:{maxPending:8,maxRunning:2,requestsPerMinute:60,dailyTokens:250000,monthlyTokens:7750000},subject:{maxPending:4,maxRunning:1,requestsPerMinute:30,dailyTokens:100000,monthlyTokens:3100000},maxTenants:1024,maxSubjectsPerTenant:1024});
      window.policies={alpha:policy("alpha"),beta:policy("beta")};
      window.requests=[];window.pending=[];window.deferWrites=false;window.deferReads=false;window.rejectStatus=0;
      window.complete=index=>{const pending=window.pending[index];pending.resolve(pending.commit());};
      async function api(path,options={}){
        const method=options.method||"GET",body=options.body?JSON.parse(options.body):null;
        window.requests.push({path,method,body});
        const match=/^\\/integrations\\/clients\\/(alpha|beta)\\/business-tenant-policy$/.exec(path);
        if(!match)throw new Error("Unexpected request "+path);
        const id=match[1],snapshot=clone(window.policies[id]);
        const commit=()=>{
          if(method==="GET")return snapshot;
          const result={...body,revision:body.revision+1};
          window.policies[id]=clone(result);return result;
        };
        if(method!=="GET"&&window.rejectStatus)throw new AdminApiError(window.rejectStatus,"REVISION_CONFLICT");
        if(method==="GET"?window.deferReads:window.deferWrites)return await new Promise(resolve=>window.pending.push({resolve,commit}));
        return commit();
      }
      function App(){const [id,setId]=useState("alpha");return React.createElement(React.Fragment,null,
        React.createElement("button",{onClick:()=>setId("alpha")},"选择 Alpha"),
        React.createElement("button",{onClick:()=>setId("beta")},"选择 Beta"),
        React.createElement(BusinessTenantsAdmin,{key:id,api,client:client(id)}));}
      createRoot(document.getElementById("root")).render(React.createElement(App));
    </script>`);
    response.writeHead(200,{"Content-Type":"text/html; charset=utf-8"});response.end(html);
  });}};
  const server=await createServer({configFile:false,root,plugins:[react(),fixture],server:{host:"127.0.0.1",port:0},appType:"custom"});let browser;
  try {
    await server.listen();browser=await chromium.launch({headless:true});const page=await browser.newPage(),errors=[];
    page.on("pageerror",error=>errors.push(error.message));
    await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/fixture.html`);
    await run(page);assert.deepEqual(errors,[]);
  }finally{await browser?.close();await server.close();}
}
const form=page=>page.getByRole("form",{name:"业务租户配额策略",exact:true});
const open=page=>page.getByRole("button",{name:"管理业务租户配额",exact:true}).click();
const save=page=>form(page).getByRole("button",{name:"保存业务租户配额",exact:true});

test("business tenancy policy loads lazily and saves both quota levels with CAS",async()=>withPanel(async page=>{
  assert.deepEqual(await page.evaluate(()=>window.requests),[]);
  await open(page);
  await expect(form(page).getByLabel("允许创建带业务身份的新任务",{exact:true})).not.toBeChecked();
  await setChecked(form(page).getByLabel("允许创建带业务身份的新任务",{exact:true}),true);
  await setChecked(form(page).getByLabel("新公开任务必须提供业务身份",{exact:true}),true);
  await form(page).getByLabel("每个业务租户 · 最大执行并发",{exact:true}).fill("3");
  await form(page).getByLabel("每位用户 · 每分钟请求",{exact:true}).fill("15");
  await form(page).getByLabel("应用最多业务租户数",{exact:true}).fill("200");
  await save(page).click();
  await expect(form(page).getByText("业务租户配额已保存。",{exact:true})).toBeVisible();
  const first=await page.evaluate(()=>window.requests.find(request=>request.method==="PUT"));
  assert.deepEqual(first,{path:"/integrations/clients/alpha/business-tenant-policy",method:"PUT",body:{clientId:"alpha",enabled:true,required:true,revision:0,tenant:{maxPending:8,maxRunning:3,requestsPerMinute:60,dailyTokens:250000,monthlyTokens:7750000},subject:{maxPending:4,maxRunning:1,requestsPerMinute:15,dailyTokens:100000,monthlyTokens:3100000},maxTenants:200,maxSubjectsPerTenant:1024}});
  await form(page).getByLabel("每位用户 · 最大未完成任务",{exact:true}).fill("3");
  await save(page).click();
  await expect(form(page).getByText("业务租户配额已保存。",{exact:true})).toBeVisible();
  assert.equal(await page.evaluate(()=>window.requests.filter(request=>request.method==="PUT").at(-1).body.revision),1);
  assert.equal(await page.evaluate(()=>localStorage.length),0);
}));

test("invalid quota relationships never submit a policy",async()=>withPanel(async page=>{
  await open(page);
  const running=form(page).getByLabel("每位用户 · 最大执行并发",{exact:true});
  await running.fill("5");
  await expect(save(page)).toBeDisabled();
  await running.fill("1");
  const monthly=form(page).getByLabel("每个业务租户 · 每月预留 Token",{exact:true});
  await monthly.fill("1");
  await expect(save(page)).toBeDisabled();
  await monthly.fill("7750000");
  await form(page).getByLabel("应用最多业务租户数",{exact:true}).fill("1.5");
  await expect(save(page)).toBeDisabled();
  assert.equal(await page.evaluate(()=>window.requests.filter(request=>request.method==="PUT").length),0);
}));

test("conflict and unknown save outcomes preserve drafts and require reload",async()=>withPanel(async page=>{
  await open(page);
  for(const status of [409,503]){
    await form(page).getByLabel("每个业务租户 · 最大执行并发",{exact:true}).fill("4");
    await page.evaluate(value=>{window.rejectStatus=value;},status);
    await save(page).click();
    await expect(form(page).getByRole("alert")).toContainText(status===409?"其他管理员":"保存结果未知");
    await expect(form(page).getByLabel("每个业务租户 · 最大执行并发",{exact:true})).toHaveValue("4");
    await expect(save(page)).toBeDisabled();
    await page.evaluate(()=>{window.rejectStatus=0;window.policies.alpha.revision++;window.policies.alpha.tenant.maxRunning=2;});
    await form(page).getByRole("button",{name:"重新加载业务租户配额（丢弃草稿）",exact:true}).click();
    await expect(form(page).getByLabel("每个业务租户 · 最大执行并发",{exact:true})).toHaveValue("2");
    await expect(save(page)).toBeEnabled();
  }
}));

test("late reads and writes cannot replace a newly selected application's policy",async()=>withPanel(async page=>{
  await page.evaluate(()=>{window.deferReads=true;});
  await open(page);
  await expect(page.getByText("正在加载业务租户配额…",{exact:true})).toBeVisible();
  await page.getByRole("button",{name:"选择 Beta",exact:true}).click();
  await page.evaluate(()=>{window.deferReads=false;});
  await open(page);
  await expect(form(page).getByLabel("应用最多业务租户数",{exact:true})).toHaveValue("1024");
  await page.evaluate(()=>window.complete(0));
  await form(page).getByLabel("应用最多业务租户数",{exact:true}).fill("99");
  await page.evaluate(()=>{window.deferWrites=true;});
  await save(page).click();
  await expect(form(page).getByRole("button",{name:"保存中…",exact:true})).toBeDisabled();
  await page.getByRole("button",{name:"选择 Alpha",exact:true}).click();
  await open(page);
  await expect(form(page).getByLabel("应用最多业务租户数",{exact:true})).toHaveValue("1024");
  await page.evaluate(()=>window.complete(1));
  await expect(form(page).getByLabel("应用最多业务租户数",{exact:true})).toHaveValue("1024");
  assert.equal(await page.evaluate(()=>window.policies.beta.maxTenants),99);
  assert.equal(await page.evaluate(()=>window.requests.filter(request=>request.method==="PUT").at(-1).path),"/integrations/clients/beta/business-tenant-policy");
}));
