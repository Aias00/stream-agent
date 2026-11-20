import test from "node:test";
import assert from "node:assert/strict";
import { fileURLToPath } from "node:url";
import { createServer } from "vite";
import react from "@vitejs/plugin-react";
import { chromium, expect } from "@playwright/test";

test("execution profiles edit first response and idle independently and normalize legacy data", async () => {
  const root=fileURLToPath(new URL("../../",import.meta.url));
  const fixture={
    name:"execution-profile-timeout-fixture",
    configureServer(server){
      server.middlewares.use(async (request,response,next)=>{
        if(request.url!=="/fixture.html")return next();
        const html=await server.transformIndexHtml("/fixture.html",`<!doctype html><div id="root"></div><script type="module">
          import React from "react";
          import {createRoot} from "react-dom/client";
          import {ExecutionCatalogAdmin} from "/src/ExecutionCatalogAdmin.tsx";
          const legacy={id:"legacy",revision:1,name:"旧执行配置",enabled:true,maxTaskSeconds:120,generationSeconds:90,idleSeconds:30,maxInputTokens:16000,maxOutputTokens:2048,maxRunTokens:64000};
          window.saved=[];
          async function api(path,options={}){
            if(options.method==="PUT"){const value=JSON.parse(options.body);window.saved.push(value);return {...value,revision:value.revision+1};}
            if(path.endsWith("/model-bindings"))return {items:[]};
            if(path.endsWith("/model-routes"))return {items:["default"]};
            if(path.endsWith("/execution-profiles"))return {items:[legacy]};
            throw new Error("Unexpected fixture request");
          }
          createRoot(document.getElementById("root")).render(React.createElement(ExecutionCatalogAdmin,{api}));
        </script>`);
        response.writeHead(200,{"Content-Type":"text/html; charset=utf-8"});response.end(html);
      });
    },
  };
  const server=await createServer({configFile:false,root,plugins:[react(),fixture],server:{host:"127.0.0.1",port:0},appType:"custom"});
  let browser;
  try {
    await server.listen();browser=await chromium.launch({headless:true});
    const page=await browser.newPage();const errors=[];page.on("pageerror",error=>errors.push(error.message));
    await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/fixture.html`);
    const first=page.getByLabel("首响应最长秒数"),idle=page.getByLabel("流式空闲秒数"),generation=page.getByLabel("生成最长秒数");
    const save=page.getByRole("button",{name:"保存执行配置",exact:true});
    await expect(first).toHaveValue("60");await expect(idle).toHaveValue("15");
    await page.getByRole("button",{name:"旧执行配置 · 启用",exact:true}).click();
    await expect(first).toHaveValue("30");await expect(idle).toHaveValue("30");
    await first.fill("60");await idle.fill("5");await save.click();
    await expect.poll(()=>page.evaluate(()=>window.saved.length)).toBe(1);
    assert.deepEqual(await page.evaluate(()=>({first:window.saved[0].firstResponseSeconds,idle:window.saved[0].idleSeconds})),{first:60,idle:5});
    await first.fill("0");assert.equal(await first.evaluate(element=>element.checkValidity()),false);await save.click();
    assert.equal(await page.evaluate(()=>window.saved.length),1);
    await first.fill("60");await generation.fill("20");await expect(first).toHaveAttribute("max","20");
    assert.equal(await first.evaluate(element=>element.checkValidity()),false);
    await first.fill("20");await save.click();await expect.poll(()=>page.evaluate(()=>window.saved.length)).toBe(2);
    assert.deepEqual(await page.evaluate(()=>({first:window.saved[1].firstResponseSeconds,idle:window.saved[1].idleSeconds,generation:window.saved[1].generationSeconds})),{first:20,idle:5,generation:20});
    assert.deepEqual(errors,[]);
  } finally {await browser?.close();await server.close();}
});
