import test from "node:test";
import assert from "node:assert/strict";
import {fileURLToPath} from "node:url";
import {createServer} from "vite";
import react from "@vitejs/plugin-react";
import {chromium,expect} from "@playwright/test";

test("ACL editor saves independent Agent grants with exact app/tenant scope and preserves conflicts",async()=>{
 const fixture={name:"acl-fixture",configureServer(server){server.middlewares.use(async(req,res,next)=>{
  if(req.url!=="/fixture.html")return next();
  const html=await server.transformIndexHtml("/fixture.html",`<!doctype html><div id="root"></div><script type="module">
   import React from "react";import {createRoot} from "react-dom/client";import {AgentAclEditor} from "/src/AgentAclEditor.tsx";import {AdminApiError} from "/src/admin-api.ts";
   window.requests=[];window.conflict=false;const api=async(path,options={})=>{window.requests.push({path,...options});if(options.method==="PUT"){if(window.conflict)throw new AdminApiError(409,"REVISION_CONFLICT");const body=JSON.parse(options.body);return {...body,revision:body.revision+1};}const q=new URL(path,"http://fixture").searchParams;return {agentId:"reviewer",clientId:q.get("clientId"),businessTenant:q.get("businessTenant"),revision:0,permissions:[]};};
   createRoot(document.getElementById("root")).render(React.createElement(AgentAclEditor,{api,agentId:"reviewer"}));
  </script>`);res.writeHead(200,{"Content-Type":"text/html"});res.end(html);
 });}};
 const server=await createServer({configFile:false,root:fileURLToPath(new URL("../../",import.meta.url)),plugins:[react(),fixture],server:{host:"127.0.0.1",port:0},appType:"custom"});let browser;
 try{
  await server.listen();browser=await chromium.launch({headless:true});const page=await browser.newPage();await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/fixture.html`);
  assert.deepEqual(await page.evaluate(()=>window.requests),[]);
  await page.getByLabel("授权应用 ID").fill("triage");await page.getByLabel("授权租户",{exact:true}).fill("TenantA");await page.getByRole("button",{name:"读取 Agent 权限"}).click();
  await expect(page.getByLabel("资源与动作授权 JSON")).toHaveValue("[]");
  const permissions=[{resource:"github:repository:apache/shenyu",actions:["pull_request:comment"]}];
  await page.getByLabel("资源与动作授权 JSON").fill(JSON.stringify(permissions));await page.getByRole("button",{name:"保存 Agent 权限"}).click();await expect(page.getByRole("status")).toHaveText("Agent 权限已保存。");
  const write=await page.evaluate(()=>window.requests.find(r=>r.method==="PUT"));assert.deepEqual(JSON.parse(write.body),{agentId:"reviewer",clientId:"triage",businessTenant:"TenantA",revision:0,permissions});
  await page.evaluate(()=>window.conflict=true);await page.getByRole("button",{name:"保存 Agent 权限"}).click();await expect(page.getByRole("alert")).toBeVisible();await expect(page.getByRole("button",{name:"保存 Agent 权限"})).toBeDisabled();await expect(page.getByLabel("资源与动作授权 JSON")).toHaveValue(JSON.stringify(permissions,null,2));
  await page.getByLabel("授权租户",{exact:true}).fill("TenantB");await expect(page.getByRole("button",{name:"保存 Agent 权限"})).toHaveCount(0);
 }finally{await browser?.close();await server.close();}
});
