import {setChecked} from '../arco-select.mjs';
import test from "node:test";
import assert from "node:assert/strict";
import {fileURLToPath} from "node:url";
import {createServer} from "vite";
import react from "@vitejs/plugin-react";
import {chromium,expect} from "@playwright/test";

test("Agent tool selection stores references without embedding permissions",async()=>{
 const fixture={name:"agent-tools-fixture",configureServer(server){server.middlewares.use(async(req,res,next)=>{
  if(req.url!=="/fixture.html")return next();
  const html=await server.transformIndexHtml("/fixture.html",`<!doctype html><div id="root"></div><script type="module">
   import React,{useState} from "react";import {createRoot} from "react-dom/client";import {AgentToolsEditor} from "/src/AgentToolsEditor.tsx";
   const api=async()=>({items:[{name:"clock_now",version:"1",executor:"MODEL",operations:["INVOKE"],available:true,effect:"READ"},{name:"review_submit",version:"1",executor:"ADAPTER",operations:["COMMENT","APPROVE"],available:true,effect:"EXTERNAL"}]});
   window.changes=[];function App(){const [tools,setTools]=useState([{ref:"clock_now@1"}]);return React.createElement(AgentToolsEditor,{api,value:tools,fallback:[],onChange:value=>{window.changes.push(value);setTools(value);}});}
   createRoot(document.getElementById("root")).render(React.createElement(App));
  </script>`);res.writeHead(200,{"Content-Type":"text/html"});res.end(html);
 });}};
 const server=await createServer({configFile:false,root:fileURLToPath(new URL("../../",import.meta.url)),plugins:[react(),fixture],server:{host:"127.0.0.1",port:0},appType:"custom"});let browser;
 try{
  await server.listen();browser=await chromium.launch({headless:true});const page=await browser.newPage();const errors=[];page.on("pageerror",e=>errors.push(e.message));
  await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/fixture.html`);
  await expect(page.getByRole("checkbox",{name:/clock_now@1/})).toBeChecked();
  await setChecked(page.getByRole("checkbox",{name:/review_submit@1/}),true);
  let tools=await page.evaluate(()=>window.changes.at(-1));assert.deepEqual(tools,[{ref:"clock_now@1"},{ref:"review_submit@1"}]);
  assert.equal(await page.getByLabel("资源范围").count(),0);
  await setChecked(page.getByRole("checkbox",{name:/review_submit@1/}),false);tools=await page.evaluate(()=>window.changes.at(-1));assert.deepEqual(tools,[{ref:"clock_now@1"}]);assert.deepEqual(errors,[]);
 }finally{await browser?.close();await server.close();}
});
