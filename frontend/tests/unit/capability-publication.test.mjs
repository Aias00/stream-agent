import {choose as chooseArco,options as selectOptions} from '../arco-select.mjs';
import test from "node:test";
import assert from "node:assert/strict";
import {fileURLToPath} from "node:url";
import {createServer} from "vite";
import react from "@vitejs/plugin-react";
import {chromium,expect} from "@playwright/test";

async function withPublisher(run) {
  const root=fileURLToPath(new URL("../../",import.meta.url));
  const fixture={name:"v1-capability-publication-fixture",configureServer(server){server.middlewares.use(async(request,response,next)=>{
    if(request.url!=="/fixture.html")return next();
    const html=await server.transformIndexHtml("/fixture.html",`<!doctype html><div id="root"></div><script type="module">
      import React from "react";
      import {createRoot} from "react-dom/client";
      import {CapabilityEditor} from "/src/IntegrationsAdmin.tsx";
      import {AdminApiError} from "/src/admin-api.ts";
      window.state={checks:[],publications:[],done:0,revision:7,agentOverride:null,checkError:null,publicationError:null,holdCheck:false};
      async function api(path,options={}) {
        const state=window.state;
        if(path==="/integrations/clients")return {items:[{id:"food",name:"Food",enabled:true},{id:"interview",name:"Interview",enabled:true}],nextCursor:null};
        if(path.endsWith("/retrieval-profiles")){const clientId=path.includes("/food/")?"food":"interview";return {items:[{enabled:true,profile:{clientId,id:"reference",revision:2,libraries:["public"],topK:4}},{enabled:false,profile:{clientId,id:"retired",revision:1,libraries:["old"],topK:1}}]};}
        const body=JSON.parse(options.body);
        if(path==="/integrations/capabilities/validate") {
          state.checks.push({method:options.method,body});
          if(state.checkError==="transport")throw new TypeError("preflight network failure");
          if(state.checkError)throw new AdminApiError(400,state.checkError);
          const checked={agentId:state.agentOverride??body.agentId,agentRevision:state.revision};
          if(state.holdCheck)return await new Promise(resolve=>{window.finishCheck=()=>resolve(checked);});
          return checked;
        }
        if(path.startsWith("/integrations/capabilities?")) {
          state.publications.push({path,method:options.method,body});
          if(state.publicationError==="unknown")throw new TypeError("publication response lost after write");
          if(state.publicationError)throw new AdminApiError(409,state.publicationError);
          return {capability:body};
        }
        throw new Error("Unexpected publication request: "+path);
      }
      const editor=createRoot(document.getElementById("root"));window.unmountPublisher=()=>editor.unmount();
      editor.render(React.createElement(CapabilityEditor,{api,done:()=>{window.state.done++;}}));
    </script>`);
    response.writeHead(200,{"Content-Type":"text/html; charset=utf-8"});response.end(html);
  });}};
  const server=await createServer({configFile:false,root,plugins:[react(),fixture],server:{host:"127.0.0.1",port:0},appType:"custom"});let browser;
  try {
    await server.listen();browser=await chromium.launch({headless:true});const page=await browser.newPage(),errors=[];
    page.on("pageerror",error=>errors.push(error.message));await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/fixture.html`);
    await expect(page.getByRole("button",{name:"发布不可变能力版本",exact:true})).toBeVisible();await run(page);assert.deepEqual(errors,[]);
  }finally{await browser?.close();await server.close();}
}
async function prepare(page) {
  await page.getByLabel("能力 ID",{exact:true}).fill("menu.summary");
  await page.getByLabel("版本",{exact:true}).fill("2");
  await page.getByLabel("专用 Agent ID",{exact:true}).fill("menu-agent");
  await page.getByLabel("Provider 绑定 ID（可留空）",{exact:true}).fill("food-model");
  await page.getByRole("textbox",{name:"结果 JSON Schema",exact:true}).fill(JSON.stringify({type:"object",properties:{answer:{type:"string"}},required:["answer"],additionalProperties:false}));
}
const publish=page=>page.getByRole("button",{name:"发布不可变能力版本",exact:true}).click();
const state=page=>page.evaluate(()=>window.state);
const submitAgain=page=>page.locator("form").evaluate(form=>form.dispatchEvent(new Event("submit",{bubbles:true,cancelable:true})));

test("v1 publication validates the exact draft and pins the Agent revision returned by the server",async()=>withPublisher(async page=>{
  await prepare(page);await page.evaluate(()=>window.state.revision=23);await publish(page);
  await expect.poll(async()=>(await state(page)).done).toBe(1);
  const saved=await state(page);assert.equal(saved.checks.length,1);assert.equal(saved.publications.length,1);
  assert.equal(saved.publications[0].path,"/integrations/capabilities?expectedAgentRevision=23");
  assert.equal(saved.checks[0].method,"POST");assert.equal(saved.publications[0].method,"POST");
  assert.deepEqual(saved.publications[0].body,saved.checks[0].body);
  assert.equal(saved.publications[0].body.modelBindingId,"food-model");assert.equal(saved.publications[0].body.executionProfileId,null);
  assert.equal(saved.publications[0].body.id,"menu.summary");assert.equal(saved.publications[0].body.version,"2");
  assert.equal(Object.hasOwn(saved.publications[0].body,"retrievalProfile"),false);
}));

test("RAG publication preserves the selected application and immutable strategy version across preflight and write",async()=>withPublisher(async page=>{
  await prepare(page);
  await page.getByLabel("检索策略所属应用",{exact:true}).fill("food-development");
  await page.getByLabel("检索策略 ID",{exact:true}).fill("menu-reference");
  await page.getByLabel("检索策略版本",{exact:true}).fill("3");
  await publish(page);await expect.poll(async()=>(await state(page)).done).toBe(1);
  const saved=await state(page),expected={clientId:"food-development",id:"menu-reference",revision:3};
  assert.deepEqual(saved.checks[0].body.retrievalProfile,expected);
  assert.deepEqual(saved.publications[0].body.retrievalProfile,expected);
}));

for(const failure of ["PROCESSOR_PUBLICATION_INCOMPATIBLE","transport"])test(`v1 ${failure} preflight failure preserves an editable draft and never publishes`,async()=>withPublisher(async page=>{
  await prepare(page);await page.evaluate(failure=>window.state.checkError=failure,failure);await publish(page);
  await expect(page.getByRole("alert")).toBeVisible();assert.equal((await state(page)).publications.length,0);
  await expect(page.getByLabel("能力 ID",{exact:true})).toHaveValue("menu.summary");await expect(page.getByLabel("版本",{exact:true})).toHaveValue("2");
  await expect(page.getByLabel("能力 ID",{exact:true})).toBeEnabled();await expect(page.getByRole("button",{name:"已核对发布记录，继续编辑",exact:true})).toHaveCount(0);
  await page.evaluate(()=>window.state.checkError=null);await publish(page);await expect.poll(async()=>(await state(page)).done).toBe(1);
  assert.equal((await state(page)).checks.length,2);assert.equal((await state(page)).publications.length,1);
}));

test("v1 preflight locks the draft and duplicate submits cannot create a second publication",async()=>withPublisher(async page=>{
  await prepare(page);await page.evaluate(()=>window.state.holdCheck=true);await publish(page);
  await expect(page.getByLabel("能力 ID",{exact:true})).toBeDisabled();await submitAgain(page);
  assert.equal((await state(page)).checks.length,1);assert.equal((await state(page)).publications.length,0);
  await page.evaluate(()=>window.finishCheck());await expect.poll(async()=>(await state(page)).done).toBe(1);assert.equal((await state(page)).publications.length,1);
}));

test("leaving the v1 publisher during preflight cannot trigger a delayed publication",async()=>withPublisher(async page=>{
  await prepare(page);await page.evaluate(()=>window.state.holdCheck=true);await publish(page);
  await expect(page.getByRole("button",{name:"发布不可变能力版本",exact:true})).toBeDisabled();
  await page.evaluate(async()=>{window.unmountPublisher();window.finishCheck();await new Promise(resolve=>setTimeout(resolve,0));});
  const result=await state(page);assert.equal(result.checks.length,1);assert.equal(result.publications.length,0);assert.equal(result.done,0);
}));

test("an unknown v1 write outcome stays locked until explicit acknowledgement and never automatically retries",async()=>withPublisher(async page=>{
  await prepare(page);await page.evaluate(()=>window.state.publicationError="unknown");await publish(page);
  await expect(page.getByRole("alert")).toContainText("发布结果未知");await expect(page.getByLabel("版本",{exact:true})).toBeDisabled();
  await submitAgain(page);assert.equal((await state(page)).checks.length,1);assert.equal((await state(page)).publications.length,1);assert.equal((await state(page)).done,0);
  await page.getByRole("button",{name:"已核对发布记录，继续编辑",exact:true}).click();
  await expect(page.getByLabel("版本",{exact:true})).toBeEnabled();assert.equal((await state(page)).publications.length,1);
  await page.getByLabel("版本",{exact:true}).fill("3");await page.evaluate(()=>window.state.publicationError=null);await publish(page);
  await expect.poll(async()=>(await state(page)).done).toBe(1);const result=await state(page);assert.equal(result.publications.length,2);assert.equal(result.publications[1].body.version,"3");
}));

test("v1 rejects a successful preflight response for a different Agent before any write",async()=>withPublisher(async page=>{
  await prepare(page);await page.evaluate(()=>window.state.agentOverride="unrelated-agent");await publish(page);
  await expect(page.getByRole("alert")).toBeVisible();assert.equal((await state(page)).publications.length,0);assert.equal((await state(page)).done,0);
  await expect(page.getByLabel("专用 Agent ID",{exact:true})).toHaveValue("menu-agent");await expect(page.getByLabel("专用 Agent ID",{exact:true})).toBeEnabled();
}));

test("published RAG selector excludes disabled versions and clears the prior binding on application change",async()=>withPublisher(async page=>{
 await prepare(page);await page.getByRole("button",{name:"选择已发布检索策略",exact:true}).click();
 await chooseArco(page.getByLabel("选择应用",{exact:true}),"food");
 assert.equal((await selectOptions(page.getByRole("combobox",{name:"选择策略版本",exact:true}))).length,2);
 await chooseArco(page.getByLabel("选择策略版本",{exact:true}),"reference@2");
 await expect(page.getByLabel("检索策略所属应用",{exact:true})).toHaveValue("food");
 await chooseArco(page.getByLabel("选择应用",{exact:true}),"interview");
 await expect(page.getByLabel("检索策略 ID",{exact:true})).toHaveValue("");
 await chooseArco(page.getByLabel("选择策略版本",{exact:true}),"reference@2");
 await publish(page);await expect.poll(async()=>(await state(page)).done).toBe(1);
 assert.deepEqual((await state(page)).publications[0].body.retrievalProfile,{clientId:"interview",id:"reference",revision:2});
}));
