import test from "node:test";
import assert from "node:assert/strict";
import { fileURLToPath } from "node:url";
import { createServer } from "vite";
import react from "@vitejs/plugin-react";
import { chromium, expect } from "@playwright/test";

async function withCatalog(run,{failFirst=[]}={}) {
  const root=fileURLToPath(new URL("../../",import.meta.url));
  const fixture={name:"admin-catalog-pagination-fixture",configureServer(server){server.middlewares.use(async(request,response,next)=>{
    if(request.url!=="/fixture.html")return next();
    const html=await server.transformIndexHtml("/fixture.html",`<!doctype html><div id="root"></div><script type="module">
      import React from "react";
      import {createRoot} from "react-dom/client";
      import {IntegrationsAdmin} from "/src/IntegrationsAdmin.tsx";
      const names=["Alpha","Beta"];
      const catalogs={
        clients:names.map(name=>({id:name.toLowerCase(),name:"App "+name,environment:"test",enabled:true,revision:1,grants:[],scopes:["tasks:read"],maxPending:16,maxRunning:4,requestsPerMinute:60,dailyTokens:1000000,maxTaskSeconds:120})),
        "model-bindings":names.map(name=>({id:"model-"+name.toLowerCase(),name:"Model "+name,revision:1,enabled:true,route:"default",model:"fixture-model"})),
        "execution-profiles":names.map(name=>({id:"profile-"+name.toLowerCase(),name:"Profile "+name,revision:1,enabled:true,maxTaskSeconds:120,generationSeconds:90,firstResponseSeconds:60,idleSeconds:15,maxInputTokens:16000,maxOutputTokens:2048,maxRunTokens:64000})),
        capabilities:names.map(name=>({enabled:true,definition:{schemaHash:"fixture",capability:{id:name.toLowerCase()+".cap",version:"1",agentId:"generate",inputSchema:{type:"object"},resultSchema:{type:"object"},deadlineSeconds:120}}})),
      };
      const revisions=Object.fromEntries(Object.keys(catalogs).map(kind=>[kind,0]));
      const failFirst=new Set(${JSON.stringify(failFirst)});
      const copy=value=>JSON.parse(JSON.stringify(value));
      window.pages=[];window.reads=[];window.saves=[];
      window.completePage=index=>window.pages[index].resolve(window.pages[index].snapshot);
      window.failPage=index=>window.pages[index].reject(new Error("fixture page unavailable"));
      async function api(path,options={}){
        const url=new URL(path,"http://fixture"),parts=url.pathname.split("/"),kind=parts[2];
        if(options.method==="POST" && url.pathname.endsWith("/keys"))return {credential:{id:"fixture-key",clientId:parts[3],scopes:["tasks:read"],expiresAt:Date.now()+3600000,revoked:false,createdAt:Date.now()},apiKey:"fixture-one-time-key-only"};
        if(options.method==="PUT"){
          const value=JSON.parse(options.body);window.saves.push({path,method:options.method,value});
          if(kind==="capabilities"){
            const current=catalogs.capabilities.find(entry=>entry.definition.capability.id===decodeURIComponent(parts[3]) && entry.definition.capability.version===decodeURIComponent(parts[5]));
            if(!current)throw new Error("Unknown capability save");current.enabled=value.enabled;revisions[kind]++;return copy(current);
          }
          const index=catalogs[kind].findIndex(item=>item.id===decodeURIComponent(parts[3]));
          if(index<0)throw new Error("Unknown catalog save");
          const saved={...value,revision:value.revision+1};catalogs[kind][index]=saved;revisions[kind]++;return copy(saved);
        }
        if(options.method)throw new Error("Unexpected fixture mutation: "+path);
        window.reads.push(path);
        if(catalogs[kind] && parts.length===3){
          if(url.searchParams.has("cursor")){
            if(url.searchParams.get("limit")!=="100")throw new Error("Pagination limit missing");
            // Ignore abort deliberately: late servers are allowed to respond. The UI
            // must reject stale page data itself, not rely on this fake transport.
            const snapshot={items:copy(catalogs[kind]),nextCursor:null};
            return new Promise((resolve,reject)=>window.pages.push({kind,path,signal:options.signal,snapshot,resolve,reject}));
          }
          if(failFirst.delete(kind))throw new Error("fixture initial catalog unavailable");
          return {items:copy(catalogs[kind].slice(0,1)),nextCursor:kind+":revision="+revisions[kind]+"/page?2"};
        }
        if(url.pathname.endsWith("/model-routes"))return {items:["default"]};
        if(url.pathname.endsWith("/keys"))return {items:[],nextCursor:null};
        if(url.pathname.endsWith("/tasks"))return {items:[]};
        if(url.pathname.endsWith("/usage"))return {};
        throw new Error("Unexpected fixture request: "+path);
      }
      createRoot(document.getElementById("root")).render(React.createElement(IntegrationsAdmin,{api}));
    </script>`);
    response.writeHead(200,{"Content-Type":"text/html; charset=utf-8"});response.end(html);
  });}};
  const server=await createServer({configFile:false,root,plugins:[react(),fixture],server:{host:"127.0.0.1",port:0},appType:"custom"});let browser;
  try{
    await server.listen();browser=await chromium.launch({headless:true});const page=await browser.newPage(),errors=[];
    page.on("pageerror",error=>errors.push(error.message));
    await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/fixture.html`);
    await run(page);assert.deepEqual(errors,[]);
  }finally{await browser?.close();await server.close();}
}

const editable=[
  {kind:"clients",prefix:"App",id:"beta",idLabel:"应用 ID",load:"加载更多应用",save:"保存应用与配额"},
  {kind:"model-bindings",prefix:"Model",id:"model-beta",idLabel:"绑定 ID",load:"加载更多 Provider 绑定",save:"保存 Provider 绑定"},
  {kind:"execution-profiles",prefix:"Profile",id:"profile-beta",idLabel:"配置 ID",load:"加载更多执行配置",save:"保存执行配置"},
];
function editor(page,label){return page.locator("form").filter({has:page.getByLabel(label,{exact:true})});}
function item(page,name){return page.getByRole("button",{name:`${name} · 启用`,exact:true});}
function capability(page,id){return page.locator(".admin-row-actions").filter({has:page.getByText(`${id}@1`,{exact:true})});}
async function waitPages(page,count){await expect.poll(()=>page.evaluate(()=>window.pages.length)).toBe(count);}
async function complete(page,index){
  await page.evaluate(index=>window.completePage(index),index);
  // Flush promises and React's render before asserting that stale rows stayed absent.
  await page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
}

for(const spec of editable)test(`${spec.kind}: second page preserves the current draft and its entries can be saved`,async()=>withCatalog(async page=>{
  const form=editor(page,spec.idLabel),name=form.getByLabel("名称",{exact:true}),more=page.getByRole("button",{name:spec.load,exact:true});
  await item(page,`${spec.prefix} Alpha`).click();await name.fill("Unsaved first-page draft");
  await more.click();await waitPages(page,1);await expect(more).toBeDisabled();await expect(name).toHaveValue("Unsaved first-page draft");
  await complete(page,0);
  await expect(item(page,`${spec.prefix} Beta`)).toBeVisible();
  await expect(item(page,`${spec.prefix} Alpha`)).toHaveCount(1); // overlapping pages are deduplicated by ID
  await expect(name).toHaveValue("Unsaved first-page draft");
  const requested=await page.evaluate(()=>window.pages[0].path);
  assert.equal(new URL(requested,"http://fixture").searchParams.get("cursor"),`${spec.kind}:revision=0/page?2`);
  await item(page,`${spec.prefix} Beta`).click();await expect(form.getByLabel(spec.idLabel,{exact:true})).toHaveValue(spec.id);
  await name.fill(`${spec.prefix} Beta saved`);await form.getByRole("button",{name:spec.save,exact:true}).click();
  await expect.poll(()=>page.evaluate(()=>window.saves.length)).toBe(1);
  const saved=await page.evaluate(()=>window.saves[0]);
  assert.equal(saved.path,`/integrations/${spec.kind}/${spec.id}`);assert.equal(saved.value.name,`${spec.prefix} Beta saved`);assert.equal(saved.value.revision,1);
  await expect(more).toBeEnabled();await more.click();await waitPages(page,2);await complete(page,1);
  await expect(item(page,`${spec.prefix} Beta saved`)).toBeVisible();await expect(name).toHaveValue(`${spec.prefix} Beta saved`);
}));

for(const spec of editable)test(`${spec.kind}: a page from before save cannot reappear or clear a newer load's busy state`,async()=>withCatalog(async page=>{
  const form=editor(page,spec.idLabel),name=form.getByLabel("名称",{exact:true}),more=page.getByRole("button",{name:spec.load,exact:true});
  await item(page,`${spec.prefix} Alpha`).click();await name.fill(`${spec.prefix} Alpha saved`);
  await more.click();await waitPages(page,1);
  await form.getByRole("button",{name:spec.save,exact:true}).click();
  await expect(item(page,`${spec.prefix} Alpha saved`)).toBeVisible();await expect(more).toBeEnabled();
  await name.fill("Current draft after save");await more.click();await waitPages(page,2);await expect(more).toBeDisabled();
  assert.equal(await page.evaluate(()=>window.pages[0].signal.aborted),true);
  await complete(page,0);
  await expect(more).toBeDisabled();await expect(item(page,`${spec.prefix} Beta`)).toHaveCount(0);
  await expect(item(page,`${spec.prefix} Alpha`)).toHaveCount(0);await expect(item(page,`${spec.prefix} Alpha saved`)).toHaveCount(1);
  await expect(name).toHaveValue("Current draft after save");
  await complete(page,1);await expect(item(page,`${spec.prefix} Beta`)).toBeVisible();await expect(name).toHaveValue("Current draft after save");
}));

test("capability second pages keep the publication draft and allow updating a second-page version",async()=>withCatalog(async page=>{
  const form=editor(page,"能力 ID"),more=page.getByRole("button",{name:"加载更多能力版本",exact:true});
  await form.getByLabel("能力 ID",{exact:true}).fill("draft.capability");await form.getByLabel("专用 Agent ID",{exact:true}).fill("draft-agent");
  await more.click();await waitPages(page,1);await complete(page,0);
  await expect(capability(page,"beta.cap")).toBeVisible();await expect(capability(page,"alpha.cap")).toHaveCount(1);
  await expect(form.getByLabel("能力 ID",{exact:true})).toHaveValue("draft.capability");await expect(form.getByLabel("专用 Agent ID",{exact:true})).toHaveValue("draft-agent");
  await capability(page,"beta.cap").getByRole("button",{name:"停用",exact:true}).click();
  await expect.poll(()=>page.evaluate(()=>window.saves.length)).toBe(1);
  assert.deepEqual(await page.evaluate(()=>window.saves[0]),{path:"/integrations/capabilities/beta.cap/versions/1",method:"PUT",value:{enabled:false}});
  await expect(more).toBeEnabled();await more.click();await waitPages(page,2);await complete(page,1);
  await expect(capability(page,"beta.cap").getByRole("button",{name:"启用",exact:true})).toBeVisible();
  await expect(form.getByLabel("能力 ID",{exact:true})).toHaveValue("draft.capability");
}));

test("capability refresh rejects late old pages without changing the publication draft",async()=>withCatalog(async page=>{
  const form=editor(page,"能力 ID"),more=page.getByRole("button",{name:"加载更多能力版本",exact:true});
  await form.getByLabel("能力 ID",{exact:true}).fill("draft.capability");
  await more.click();await waitPages(page,1);
  await capability(page,"alpha.cap").getByRole("button",{name:"停用",exact:true}).click();
  await expect(capability(page,"alpha.cap").getByRole("button",{name:"启用",exact:true})).toBeVisible();
  await expect(more).toBeEnabled();await more.click();await waitPages(page,2);
  await complete(page,0);await expect(more).toBeDisabled();await expect(capability(page,"beta.cap")).toHaveCount(0);
  await expect(capability(page,"alpha.cap").getByRole("button",{name:"启用",exact:true})).toBeVisible();
  await expect(form.getByLabel("能力 ID",{exact:true})).toHaveValue("draft.capability");
  await complete(page,1);await expect(capability(page,"beta.cap")).toBeVisible();await expect(form.getByLabel("能力 ID",{exact:true})).toHaveValue("draft.capability");
}));

test("failed application pagination keeps the draft and one-time key, then retries the same cursor",async()=>withCatalog(async page=>{
  const form=editor(page,"应用 ID"),name=form.getByLabel("名称",{exact:true});
  await item(page,"App Alpha").click();await name.fill("Unsaved application draft");
  await page.getByRole("button",{name:"签发新 Key",exact:true}).click();
  const secret=page.getByLabel("新签发的 API Key",{exact:true});
  await expect(secret).toHaveValue("fixture-one-time-key-only");
  await page.getByRole("button",{name:"加载更多应用",exact:true}).click();await waitPages(page,1);
  await page.evaluate(()=>window.failPage(0));
  const retry=page.getByRole("button",{name:"重试加载应用",exact:true});await expect(retry).toBeVisible();
  await expect(name).toHaveValue("Unsaved application draft");await expect(item(page,"App Alpha")).toBeVisible();
  await expect(secret).toHaveValue("fixture-one-time-key-only");
  await retry.click();await waitPages(page,2);
  assert.equal(await page.evaluate(()=>window.pages[1].path),await page.evaluate(()=>window.pages[0].path));
  await complete(page,1);await expect(item(page,"App Beta")).toBeVisible();
  await expect(name).toHaveValue("Unsaved application draft");await expect(secret).toHaveValue("fixture-one-time-key-only");
  await expect(retry).toHaveCount(0);
}));

test("failed capability pagination preserves its publication draft and existing rows during retry",async()=>withCatalog(async page=>{
  const form=editor(page,"能力 ID");
  await form.getByLabel("能力 ID",{exact:true}).fill("unsaved.capability");
  await form.getByLabel("专用 Agent ID",{exact:true}).fill("unsaved-agent");
  await page.getByRole("button",{name:"加载更多能力版本",exact:true}).click();await waitPages(page,1);
  await page.evaluate(()=>window.failPage(0));
  const retry=page.getByRole("button",{name:"重试加载能力版本",exact:true});await expect(retry).toBeVisible();
  await expect(capability(page,"alpha.cap")).toBeVisible();await expect(form.getByLabel("能力 ID",{exact:true})).toHaveValue("unsaved.capability");
  await retry.click();await waitPages(page,2);
  assert.equal(await page.evaluate(()=>window.pages[1].path),await page.evaluate(()=>window.pages[0].path));
  await complete(page,1);await expect(capability(page,"beta.cap")).toBeVisible();
  await expect(form.getByLabel("能力 ID",{exact:true})).toHaveValue("unsaved.capability");await expect(form.getByLabel("专用 Agent ID",{exact:true})).toHaveValue("unsaved-agent");
  await expect(retry).toHaveCount(0);
}));

test("an initial execution catalog failure can reload without erasing a new binding draft",async()=>withCatalog(async page=>{
  const retry=page.getByRole("button",{name:"重新加载 Provider 与执行配置",exact:true});await expect(retry).toBeVisible();
  const form=editor(page,"绑定 ID");await form.getByLabel("绑定 ID",{exact:true}).fill("unsaved-binding");
  await form.getByLabel("名称",{exact:true}).fill("Unsaved binding");
  await form.getByLabel("模型名称或路由分组",{exact:true}).fill("unsaved-model");
  await retry.click();await expect(item(page,"Model Alpha")).toBeVisible();await expect(item(page,"Profile Alpha")).toBeVisible();
  await expect(form.getByLabel("绑定 ID",{exact:true})).toHaveValue("unsaved-binding");
  await expect(form.getByLabel("名称",{exact:true})).toHaveValue("Unsaved binding");
  await expect(form.getByLabel("模型名称或路由分组",{exact:true})).toHaveValue("unsaved-model");
  await expect(retry).toHaveCount(0);
},{failFirst:["model-bindings"]}));
