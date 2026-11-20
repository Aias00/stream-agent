import test from "node:test";
import assert from "node:assert/strict";
import { fileURLToPath } from "node:url";
import { createServer } from "vite";
import react from "@vitejs/plugin-react";
import { chromium, expect } from "@playwright/test";

async function withAdmin(run) {
  const root=fileURLToPath(new URL("../../",import.meta.url));
  const fixture={name:"admin-save-selection-fixture",configureServer(server){server.middlewares.use(async(request,response,next)=>{
    if(request.url!=="/fixture.html")return next();
    const html=await server.transformIndexHtml("/fixture.html",`<!doctype html><div id="root"></div><script type="module">
      import React from "react";
      import {createRoot} from "react-dom/client";
      import {IntegrationsAdmin} from "/src/IntegrationsAdmin.tsx";
      const clients=["Alpha","Beta"].map(name=>({id:name.toLowerCase(),name,environment:"test",enabled:true,revision:1,grants:[],scopes:["tasks:read"],maxPending:16,maxRunning:4,requestsPerMinute:60,dailyTokens:1000000,maxTaskSeconds:120}));
      const bindings=["Alpha","Beta"].map(name=>({id:"binding-"+name.toLowerCase(),name:"Model "+name,revision:1,enabled:true,route:"default",model:"example-model"}));
      const profiles=["Alpha","Beta"].map(name=>({id:"profile-"+name.toLowerCase(),name:"Profile "+name,revision:1,enabled:true,maxTaskSeconds:120,generationSeconds:90,idleSeconds:15,maxInputTokens:16000,maxOutputTokens:2048,maxRunTokens:64000}));
      window.pendingSaves=[];window.reads={};window.finished=[];
      window.completeSave=(index,fail=false)=>{
        const pending=window.pendingSaves[index];
        if(fail)pending.reject(new Error("rejected save "+index));
        else pending.resolve({...pending.value,revision:pending.value.revision+1});
      };
      async function api(path,options={}){
        if(options.method==="PUT"){
          const value=JSON.parse(options.body),index=window.pendingSaves.length;
          try{
            const saved=await new Promise((resolve,reject)=>window.pendingSaves.push({path,value,resolve,reject}));
            const list=path.includes("/model-bindings/")?bindings:path.includes("/execution-profiles/")?profiles:clients;
            const old=list.findIndex(item=>item.id===saved.id);if(old<0)list.push(saved);else list[old]=saved;
            return saved;
          }finally{window.finished.push(index);}
        }
        window.reads[path]=(window.reads[path]||0)+1;
        if(path.endsWith("/clients"))return{items:[...clients]};
        if(path.endsWith("/model-bindings"))return{items:[...bindings]};
        if(path.endsWith("/execution-profiles"))return{items:[...profiles]};
        if(path.endsWith("/model-routes"))return{items:["default"]};
        if(path.endsWith("/usage"))return{};
        if(path.endsWith("/keys"))return{items:[],nextCursor:null};
        if(path.endsWith("/tasks")||path.endsWith("/capabilities"))return{items:[]};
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

async function finish(page,index,fail=false){
  await page.evaluate(({index,fail})=>window.completeSave(index,fail),{index,fail});
  await expect.poll(()=>page.evaluate(index=>window.finished.includes(index),index)).toBe(true);
}

test("late application saves refresh the list without replacing a different or reselected draft",async()=>withAdmin(async page=>{
  const form=page.locator("form").filter({has:page.getByLabel("应用 ID",{exact:true})});
  const choose=name=>page.getByRole("button",{name:`${name} · 启用`,exact:true}).click();
  await choose("Alpha");await form.getByLabel("名称",{exact:true}).fill("Alpha saved");
  await form.getByRole("button",{name:"保存应用与配额",exact:true}).click();
  await choose("Beta");await form.getByLabel("名称",{exact:true}).fill("Beta unsaved draft");
  await finish(page,0);
  await expect(page.getByRole("button",{name:"Alpha saved · 启用",exact:true})).toBeVisible();
  await expect(form.getByLabel("应用 ID",{exact:true})).toHaveValue("beta");
  await expect(form.getByLabel("名称",{exact:true})).toHaveValue("Beta unsaved draft");

  await choose("Alpha saved");await form.getByLabel("名称",{exact:true}).fill("Alpha saved again");
  await form.getByRole("button",{name:"保存应用与配额",exact:true}).click();
  await choose("Beta");await choose("Alpha saved");
  await form.getByLabel("名称",{exact:true}).fill("New Alpha draft");
  await finish(page,1);
  await expect(page.getByRole("button",{name:"Alpha saved again · 启用",exact:true})).toBeVisible();
  await expect(form.getByLabel("名称",{exact:true})).toHaveValue("New Alpha draft");
  await expect(form.getByRole("button",{name:"保存应用与配额",exact:true})).toBeEnabled();
}));

for(const {prefix,idLabel,saveLabel} of [
  {prefix:"Model",idLabel:"绑定 ID",saveLabel:"保存 Provider 绑定"},
  {prefix:"Profile",idLabel:"配置 ID",saveLabel:"保存执行配置"},
])test(`late ${prefix} saves cannot replace a new draft or clear another save's busy state`,async()=>withAdmin(async page=>{
  const form=page.locator("form").filter({has:page.getByLabel(idLabel,{exact:true})});
  const choose=name=>page.getByRole("button",{name:`${prefix} ${name} · 启用`,exact:true}).click();
  const name=form.getByLabel("名称",{exact:true}),save=form.getByRole("button",{name:saveLabel,exact:true});
  await choose("Alpha");await name.fill(`${prefix} Alpha saved`);await save.click();
  await choose("Beta");await expect(name).toBeEnabled();await name.fill(`${prefix} Beta draft`);
  await finish(page,0);
  await expect(page.getByRole("button",{name:`${prefix} Alpha saved · 启用`,exact:true})).toBeVisible();
  await expect(name).toHaveValue(`${prefix} Beta draft`);await expect(save).toBeEnabled();

  // A -> B -> A must still count as a new draft, even though its ID matches.
  await choose("Alpha saved");await save.click();await choose("Beta");await choose("Alpha saved");
  await name.fill(`${prefix} Alpha new draft`);await finish(page,1);
  await expect(name).toHaveValue(`${prefix} Alpha new draft`);
  await save.click();await expect(save).toBeDisabled();
  await choose("Beta");await name.fill(`${prefix} Beta current save`);await save.click();
  await finish(page,2,true);
  await expect(save).toBeDisabled();await expect(name).toHaveValue(`${prefix} Beta current save`);
  await expect(form.getByRole("alert")).toHaveCount(0);
  await finish(page,3);
  await expect(save).toBeEnabled();await expect(name).toHaveValue(`${prefix} Beta current save`);
  await expect(page.getByRole("button",{name:`${prefix} Beta current save · 启用`,exact:true})).toBeVisible();
}));
