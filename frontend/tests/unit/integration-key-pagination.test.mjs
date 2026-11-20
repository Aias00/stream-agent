import test from "node:test";
import assert from "node:assert/strict";
import { fileURLToPath } from "node:url";
import { createServer } from "vite";
import react from "@vitejs/plugin-react";
import { chromium, expect } from "@playwright/test";

test("key history can be loaded and rotation resets pagination without retaining a copied secret", async () => {
  const root=fileURLToPath(new URL("../../",import.meta.url));
  const fixture={name:"integration-key-fixture",configureServer(server){server.middlewares.use(async(request,response,next)=>{
    if(request.url!=="/fixture.html")return next();
    const html=await server.transformIndexHtml("/fixture.html",`<!doctype html><div id="root"></div><script type="module">
      import React from "react";
      import {createRoot} from "react-dom/client";
      import {IntegrationsAdmin} from "/src/IntegrationsAdmin.tsx";
      const client={id:"alpha",name:"Alpha",environment:"test",enabled:true,revision:1,grants:[],scopes:["tasks:read"],maxPending:16,maxRunning:4,requestsPerMinute:60,dailyTokens:1000000,maxTaskSeconds:120};
      const key=(id,revoked=false)=>({id,clientId:"alpha",scopes:["tasks:read"],createdAt:1,expiresAt:Date.now()+86400000,revoked});
      let phase=0;window.keyRequests=[];
      async function api(path,options={}){
        if(path.includes("/keys")){
          window.keyRequests.push({path,method:options.method||"GET"});
          if(options.method==="POST"){phase=1;return{credential:key("new-active"),apiKey:"sa_test_one_time_fixture_secret"};}
          if(options.method==="DELETE"){phase=2;return{revoked:true};}
          if(path.includes("?cursor="))return{items:[key("history",true),key("older-history",true)],nextCursor:null};
          return{items:[key("old-active",phase===2),...(phase>0?[key("new-active")]:[]),key("history",true)],nextCursor:"cursor-1"};
        }
        if(path.endsWith("/clients"))return{items:[client]};
        if(path.endsWith("/usage"))return{};
        if(path.endsWith("/tasks")||path.endsWith("/capabilities")||path.endsWith("/model-bindings")||path.endsWith("/execution-profiles")||path.endsWith("/model-routes"))return{items:[]};
        throw new Error("Unexpected fixture request: "+path);
      }
      createRoot(document.getElementById("root")).render(React.createElement(IntegrationsAdmin,{api}));
    </script>`);
    response.writeHead(200,{"Content-Type":"text/html; charset=utf-8"});response.end(html);
  });}};
  const server=await createServer({configFile:false,root,plugins:[react(),fixture],server:{host:"127.0.0.1",port:0},appType:"custom"});let browser;
  try {
    await server.listen();browser=await chromium.launch({headless:true});const page=await browser.newPage();const errors=[];page.on("pageerror",e=>errors.push(e.message));
    await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/fixture.html`);
    await page.getByRole("button",{name:"Alpha · 启用",exact:true}).click();
    const section=page.locator("section").filter({has:page.getByRole("heading",{name:"API Key · Alpha",exact:true})});
    await expect(section.locator("code",{hasText:"old-active"})).toHaveCount(1);
    await section.getByRole("button",{name:"加载更多历史 Key",exact:true}).click();
    await expect(section.locator("code",{hasText:"older-history"})).toHaveCount(1);
    await expect(section.locator("code").filter({hasText:/^history$/})).toHaveCount(1);
    await expect(section.getByRole("button",{name:"加载更多历史 Key",exact:true})).toHaveCount(0);
    await section.getByRole("button",{name:"签发新 Key",exact:true}).click();
    const secret=section.getByLabel("新签发的 API Key");await expect(secret).toHaveValue("sa_test_one_time_fixture_secret");await expect(secret).toHaveAttribute("type","password");
    await expect(section.locator("code",{hasText:"new-active"})).toHaveCount(1);
    await expect(section.locator("code",{hasText:"older-history"})).toHaveCount(0);
    await expect(section.getByRole("button",{name:"加载更多历史 Key",exact:true})).toBeEnabled();
    await section.getByRole("button",{name:"我已保存，清除显示",exact:true}).click();await expect(secret).toHaveCount(0);
    const oldRow=section.locator(".admin-row-actions").filter({has:page.locator("code").filter({hasText:/^old-active$/})});
    await oldRow.getByRole("button",{name:"撤销",exact:true}).click();await expect(oldRow.getByText("已撤销",{exact:true})).toBeVisible();
    assert.equal((await page.evaluate(()=>window.keyRequests)).filter(r=>r.path.includes("?cursor=")).length,1);
    assert.deepEqual(errors,[]);
  } finally {await browser?.close();await server.close();}
});
