import {setChecked} from '../arco-select.mjs';
import {choose as chooseArco,options as selectOptions} from '../arco-select.mjs';
import test from "node:test";
import assert from "node:assert/strict";
import { fileURLToPath } from "node:url";
import { createServer } from "vite";
import react from "@vitejs/plugin-react";
import { chromium, expect } from "@playwright/test";

// Exercise the real component in a browser: an absent controlled-select value
// otherwise appears to be the first available route without updating React state.
test("an unavailable model route can be replaced or disabled explicitly", async () => {
  const root=fileURLToPath(new URL("../../",import.meta.url));
  const fixture={
    name:"execution-catalog-fixture",
    configureServer(server){
      server.middlewares.use(async (request,response,next)=>{
        if(request.url!=="/fixture.html")return next();
        const html=await server.transformIndexHtml("/fixture.html",`<!doctype html><div id="root"></div><script type="module">
          import React from "react";
          import {createRoot} from "react-dom/client";
          import {ExecutionCatalogAdmin} from "/src/ExecutionCatalogAdmin.tsx";
          const binding={id:"old-binding",revision:1,name:"旧绑定",enabled:true,route:"removed",model:"example-model"};
          window.saved=[];
          async function api(path,options={}){
            if(options.method==="PUT"){const value=JSON.parse(options.body);window.saved.push(value);return {...value,revision:value.revision+1};}
            if(path.endsWith("/model-bindings"))return {items:[binding]};
            if(path.endsWith("/model-routes"))return {items:["default"]};
            if(path.endsWith("/execution-profiles"))return {items:[]};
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
    const url=`http://127.0.0.1:${server.httpServer.address().port}/fixture.html`;
    await page.goto(url);await page.getByRole("button",{name:"旧绑定 · 启用",exact:true}).click();
    const form=page.locator("form").first(),route=form.getByRole("combobox",{name:"Provider（部署接入）",exact:true}),save=form.getByRole("button",{name:"保存 Provider 绑定",exact:true});
    await expect(route).toHaveAttribute('data-value','removed');const selected=(await selectOptions(route)).find(x=>x.value==='removed');assert.equal(selected.text,'removed（不可用）');assert.equal(selected.disabled,true);await expect(save).toBeDisabled();
    await chooseArco(route,"default");await expect(save).toBeEnabled();await save.click();
    await expect.poll(()=>page.evaluate(()=>window.saved.length)).toBe(1);
    assert.deepEqual(await page.evaluate(()=>({route:window.saved[0].route,enabled:window.saved[0].enabled})),{route:"default",enabled:true});
    await page.reload();await page.getByRole("button",{name:"旧绑定 · 启用",exact:true}).click();
    await setChecked(form.getByLabel("允许执行"),false);await expect(save).toBeEnabled();await save.click();
    await expect.poll(()=>page.evaluate(()=>window.saved.length)).toBe(1);
    assert.deepEqual(await page.evaluate(()=>({route:window.saved[0].route,enabled:window.saved[0].enabled})),{route:"removed",enabled:false});
    assert.deepEqual(errors,[]);
  } finally {await browser?.close();await server.close();}
});
