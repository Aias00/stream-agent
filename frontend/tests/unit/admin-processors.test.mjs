import {setChecked} from '../arco-select.mjs';
import {choose as chooseArco,options as selectOptions} from '../arco-select.mjs';
import test from "node:test";
import assert from "node:assert/strict";
import {fileURLToPath} from "node:url";
import {createServer} from "vite";
import react from "@vitejs/plugin-react";
import {chromium,expect} from "@playwright/test";

const contextPlan={bindings:[{kind:"CONTEXT",id:"context.static",version:"1",config:{text:"Original reference"}}]};
async function withEditor(run,options={}) {
  const root=fileURLToPath(new URL("../../",import.meta.url));
  const fixture={name:"agent-processor-fixture",configureServer(server){server.middlewares.use(async(request,response,next)=>{
    if(request.url!=="/fixture.html")return next();
    const html=await server.transformIndexHtml("/fixture.html",`<!doctype html><div id="root"></div><script type="module">
      import React from "react";
      import {createRoot} from "react-dom/client";
      import {AgentEditor} from "/src/Admin.tsx";
      import {AdminApiError} from "/src/admin-api.ts";
      const options=${JSON.stringify(options).replaceAll("<","\\u003c")};
      const catalog=[
        {id:"context.static",version:"1",kind:"CONTEXT",description:"Reference content",configSchema:{type:"object"}},
        {id:"model.output-limit",version:"1",kind:"MODEL",description:"Bound output",configSchema:{type:"object"}},
        {id:"tool.deny",version:"1",kind:"TOOL_POLICY",description:"Veto tools",configSchema:{type:"object"}},
        {id:"result.required-fields",version:"1",kind:"RESULT",description:"Require fields",configSchema:{type:"object"}},
        {id:"context.fixture",version:"3",kind:"CONTEXT",description:"Custom deployed processor",configSchema:null},
      ];
      const agent={id:"default",revision:1,name:"Fixture Agent",systemPrompt:"Be accurate",enabled:true,contextMaxCharacters:16000,historyTurns:0,ragTopK:4,maxInputTokens:8000,maxOutputTokens:2000,maxRunTokens:12000,allowedTools:[],maxToolCalls:8,maxToolRetries:2,updatedAt:1,...(options.plan?{processors:options.plan}:{})};
      window.state={agent,catalog,catalogFailure:Boolean(options.catalogFailure),validationFailure:false,validationMismatch:false,putFailure:"",holdValidation:false,requests:[],saved:[]};
      async function api(path,request={}) {
        const state=window.state,body=request.body?JSON.parse(request.body):null,method=request.method||"GET";
        state.requests.push({path,method,body});
        if(path==="/agents/limits")return {contextMaxCharacters:12000,ragTopK:3,maxInputTokens:6000,maxOutputTokens:1000,maxRunTokens:10000,maxToolCalls:4,maxToolRetries:1};
        if(path==="/agents/assist") {
          const result={configuration:{...body.configuration,id:body.creation?"generated-assistant":body.configuration.id,name:"AI Assistant",systemPrompt:"Generated safe instructions",allowedTools:[]},summary:"Review generated configuration"};
          if(options.holdAssistant)return await new Promise(resolve=>{window.completeAssistant=()=>resolve(result);});
          return result;
        }
        if(path==="/execution-processors") {
          if(state.catalogFailure)throw new AdminApiError(503,"unavailable");
          return {items:structuredClone(state.catalog),nextCursor:null};
        }
        if(path==="/agents/validate") {
          if(state.validationFailure)throw new AdminApiError(400,"invalid_console_request");
          const result={agentId:body.id,revision:body.revision,processorCount:body.processors?.bindings.length||0,processorPlanSha256:body.processors?"a".repeat(64):null};
          if(state.validationMismatch)result.processorCount++;
          if(state.holdValidation)return await new Promise(resolve=>{window.completeValidation=()=>resolve(result);});
          return result;
        }
        if(path==="/agents/default" && method==="GET")return structuredClone(state.agent);
        if(path==="/agents/default" && method==="PUT") {
          if(state.putFailure==="conflict")throw new AdminApiError(409,"revision_conflict");
          state.agent={...body,revision:body.revision+1,updatedAt:Date.now()};
          if(state.putFailure==="unknown")throw new TypeError("response lost after commit");
          return structuredClone(state.agent);
        }
        throw new Error("Unexpected request "+path);
      }
      const overview={authenticationEnabled:true,provider:{mode:"fake",chatModel:"fixture",asrModel:"",ttsModel:"",ttsEnabled:false,apiKeyConfigured:false},deploymentTools:{enabled:true,allowWrites:false,allowed:[]},counts:{tenants:1,users:1,sessions:0,activeRuns:0},permissions:[]};
      if(options.creation){agent.id="";agent.name="";agent.revision=0;agent.updatedAt=0;}
      const editorRoot=createRoot(document.getElementById("root"));window.unmountEditor=()=>editorRoot.unmount();
      editorRoot.render(React.createElement(AgentEditor,{api,overview,agentId:"default",...(options.creation?{creation:agent}:{}),onSaved:config=>window.state.saved.push(config)}));
    </script>`);
    response.writeHead(200,{"Content-Type":"text/html; charset=utf-8"});response.end(html);
  });}};
  const server=await createServer({configFile:false,root,plugins:[react(),fixture],server:{host:"127.0.0.1",port:0},appType:"custom"});let browser;
  try {
    await server.listen();browser=await chromium.launch({headless:true,...(process.env.PLAYWRIGHT_EXECUTABLE_PATH?{executablePath:process.env.PLAYWRIGHT_EXECUTABLE_PATH}:{})});const page=await browser.newPage(),errors=[];
    page.on("pageerror",error=>errors.push(error.message));await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/fixture.html`);
    await expect(page.locator('input[name="name"]')).toHaveValue(options.creation?"":"Fixture Agent");
    await page.getByText("高级设置 · 执行处理器",{exact:true}).click();
    await run(page);assert.deepEqual(errors,[]);
  }finally{await browser?.close();await server.close();}
}
const save=page=>page.getByRole("button",{name:"保存配置",exact:true}).click();
const requests=(page,method)=>page.evaluate(method=>window.state.requests.filter(request=>request.method===method),method);
async function add(page,key){await chooseArco(page.getByLabel("添加已部署处理器",{exact:true}),key);await page.getByRole("button",{name:"添加处理器",exact:true}).click();}
async function submitAgain(page){await page.getByRole("form",{name:"Agent 配置",exact:true}).evaluate(form=>form.dispatchEvent(new Event("submit",{bubbles:true,cancelable:true})));}

test("AI fills the form directly but requires save, and advanced budgets start collapsed",async()=>withEditor(async page=>{
  await expect(page.locator('input[name="contextMaxCharacters"]')).not.toBeVisible();
  await page.getByText("高级设置 · 实际生效限制",{exact:true}).click();
  await expect(page.getByText(/设置 16000 \/ 部署 12000/)).toBeVisible();
  await page.getByLabel("你希望助手做什么？",{exact:true}).fill("Build a read-only support assistant");
  await page.getByRole("button",{name:"AI 填写表单",exact:true}).click();
  await expect(page.locator('input[name="name"]')).toHaveValue("AI Assistant");
  assert.equal((await requests(page,"PUT")).length,0);
  await save(page);await expect(page.getByText("Agent 配置已保存。",{exact:true})).toBeVisible();
  assert.equal((await requests(page,"PUT")).length,1);
  await expect(page.getByText(/已有能力版本保持冻结/)).toBeVisible();
}));

test("empty creation form gets an ID and fields without creating an Agent",async()=>withEditor(async page=>{
  await page.getByLabel("你希望助手做什么？",{exact:true}).fill("创建中文客服");
  await page.getByRole("button",{name:"AI 填写表单",exact:true}).click();
  await expect(page.locator('input[name="id"]')).toHaveValue("generated-assistant");
  await expect(page.locator('input[name="name"]')).toHaveValue("AI Assistant");
  const mutations=await requests(page,"POST");assert.equal(mutations.length,1);assert.equal(mutations[0].path,"/agents/assist");assert.equal(mutations[0].body.creation,true);
},{creation:true}));

test("late AI response cannot overwrite subsequent edits",async()=>withEditor(async page=>{
  await page.getByLabel("你希望助手做什么？",{exact:true}).fill("Help configure");
  await page.getByRole("button",{name:"AI 填写表单",exact:true}).click();
  await page.waitForFunction(()=>typeof window.completeAssistant==="function");
  await page.locator('input[name="name"]').fill("My later edit");
  await page.evaluate(()=>window.completeAssistant());
  await expect(page.getByRole("button",{name:"AI 填写表单",exact:true})).toBeEnabled();
  await expect(page.locator('input[name="name"]')).toHaveValue("My later edit");
  await expect(page.getByRole("button",{name:"应用草稿到表单",exact:true})).toHaveCount(0);
},{holdAssistant:true}));

test("processor rules configure all builtins and preserve the explicit order through validation and save",async()=>withEditor(async page=>{
  await add(page,"context.static@1");await page.getByLabel("补充上下文",{exact:true}).fill("Use the approved menu glossary.");
  await add(page,"model.output-limit@1");await page.getByLabel("模型输出字符上限",{exact:true}).fill("800");
  await add(page,"tool.deny@1");await page.getByLabel("禁止调用的工具",{exact:true}).fill("memory_put\nsandbox_execute");
  await add(page,"result.required-fields@1");await page.getByLabel("结果必需字段",{exact:true}).fill("answer, sources");
  await page.getByRole("button",{name:"上移 result.required-fields@1",exact:true}).click();
  await page.getByRole("button",{name:"上移 result.required-fields@1",exact:true}).click();
  await page.getByRole("button",{name:"下移 context.static@1",exact:true}).click();
  await save(page);await expect(page.getByText("Agent 配置已保存。",{exact:true})).toBeVisible();
  const writes=await requests(page,"PUT"),preflight=(await requests(page,"POST"))[0];assert.equal(writes.length,1);assert.deepEqual(preflight.body,writes[0].body);
  assert.deepEqual(writes[0].body.processors.bindings.map(item=>item.id),["result.required-fields","context.static","model.output-limit","tool.deny"]);
  assert.deepEqual(writes[0].body.processors.bindings.map(item=>item.config),[{fields:["answer","sources"]},{text:"Use the approved menu glossary."},{max_characters:800},{tools:["memory_put","sandbox_execute"]}]);
  await page.getByRole("button",{name:"删除 tool.deny@1",exact:true}).click();await save(page);
  await expect.poll(async()=>(await requests(page,"PUT")).length).toBe(2);
  assert.equal((await requests(page,"PUT"))[1].body.processors.bindings.length,3);
}));

test("an unavailable version stays intact and only an otherwise unchanged disable can be saved",async()=>withEditor(async page=>{
  const config=page.getByLabel("保留的配置 · context.static@9",{exact:true});await expect(config).toHaveValue(JSON.stringify({text:"Keep this configuration"},null,2));
  await page.locator('input[name="name"]').fill("Changed policy");await setChecked(page.getByRole("switch",{name:/接收新任务/}),false);await save(page);
  await expect(page.getByText(/以下处理器版本不可用/)).toBeVisible();assert.equal((await requests(page,"PUT")).length,0);
  await page.locator('input[name="name"]').fill("Fixture Agent");await save(page);
  await expect(page.getByText("Agent 配置已保存。",{exact:true})).toBeVisible();
  const body=(await requests(page,"PUT"))[0].body;assert.equal(body.enabled,false);assert.deepEqual(body.processors,{bindings:[{kind:"CONTEXT",id:"context.static",version:"9",config:{text:"Keep this configuration"}}]});
  await page.locator('input[name="name"]').fill("Cannot change disabled policy");await save(page);await expect(page.getByText(/以下处理器版本不可用/)).toBeVisible();assert.equal((await requests(page,"PUT")).length,1);
},{plan:{bindings:[{kind:"CONTEXT",id:"context.static",version:"9",config:{text:"Keep this configuration"}}]}}));

test("removing the last unavailable rule is explicit and validates a null plan",async()=>withEditor(async page=>{
  await page.getByRole("button",{name:"删除 context.static@9",exact:true}).click();await save(page);
  await expect(page.getByText("Agent 配置已保存。",{exact:true})).toBeVisible();
  assert.equal((await requests(page,"POST"))[0].body.processors,null);assert.equal((await requests(page,"PUT"))[0].body.processors,null);
},{plan:{bindings:[{kind:"CONTEXT",id:"context.static",version:"9",config:{text:"Keep until removed"}}]}}));

test("catalog failure preserves the saved plan and other draft edits until an explicit successful retry",async()=>withEditor(async page=>{
  await expect(page.getByText(/处理器目录读取失败/)).toBeVisible();await page.locator('input[name="name"]').fill("Keep this draft");await save(page);
  await expect(page.getByText(/请先成功读取处理器目录/)).toBeVisible();assert.equal((await requests(page,"PUT")).length,0);
  await expect(page.getByLabel("保留的配置 · context.static@1",{exact:true})).toHaveValue(/Original reference/);
  await page.evaluate(()=>window.state.catalogFailure=false);await page.getByRole("button",{name:"重试读取目录",exact:true}).click();
  await expect(page.getByLabel("补充上下文",{exact:true})).toHaveValue("Original reference");await expect(page.locator('input[name="name"]')).toHaveValue("Keep this draft");
  await save(page);await expect(page.getByText("Agent 配置已保存。",{exact:true})).toBeVisible();assert.deepEqual((await requests(page,"PUT"))[0].body.processors,contextPlan);
},{plan:contextPlan,catalogFailure:true}));

test("a catalog outage does not prevent an old Agent without a processor plan from being edited",async()=>withEditor(async page=>{
  await expect(page.getByText(/处理器目录读取失败/)).toBeVisible();await page.locator('input[name="name"]').fill("Legacy edit");await save(page);
  await expect(page.getByText("Agent 配置已保存。",{exact:true})).toBeVisible();assert.equal((await requests(page,"POST")).length,1);assert.equal((await requests(page,"PUT"))[0].body.processors,undefined);
},{catalogFailure:true}));

test("catalog outages still allow a verified disable without discarding the processor plan",async()=>withEditor(async page=>{
  await expect(page.getByText(/处理器目录读取失败/)).toBeVisible();await setChecked(page.getByRole("switch",{name:/接收新任务/}),false);await save(page);
  await expect(page.getByText("Agent 配置已保存。",{exact:true})).toBeVisible();assert.equal((await requests(page,"POST")).length,1);assert.deepEqual((await requests(page,"PUT"))[0].body.processors,contextPlan);
},{plan:contextPlan,catalogFailure:true}));

test("custom JSON drafts and server validation failures are preserved without an accidental save",async()=>withEditor(async page=>{
  await add(page,"context.fixture@3");const input=page.getByLabel("处理器 JSON 配置 · context.fixture@3",{exact:true});
  await input.fill('{"prefix":');await save(page);await expect(input).toHaveValue('{"prefix":');assert.equal((await requests(page,"POST")).length,0);assert.equal((await requests(page,"PUT")).length,0);
  await input.fill('{"prefix":"approved"}');await page.evaluate(()=>window.state.validationFailure=true);await save(page);
  await expect(page.getByText(/处理器预检未通过/)).toBeVisible();await expect(input).toHaveValue('{"prefix":"approved"}');assert.equal((await requests(page,"PUT")).length,0);
  await page.evaluate(()=>window.state.validationFailure=false);await save(page);await expect(page.getByText("Agent 配置已保存。",{exact:true})).toBeVisible();
  assert.deepEqual((await requests(page,"PUT"))[0].body.processors.bindings[0].config,{prefix:"approved"});
}));

for(const outcome of ["conflict","unknown"])test(`${outcome} mutation results require explicit reload and never repeat the write`,async()=>withEditor(async page=>{
  await page.getByLabel("补充上下文",{exact:true}).fill("Unsaved or unconfirmed draft");await page.evaluate(outcome=>window.state.putFailure=outcome,outcome);await save(page);
  await expect(page.getByText(outcome==="conflict"?/配置已被其他管理员修改/:/保存结果尚未确认/)).toBeVisible();
  await expect(page.getByRole("button",{name:"保存配置",exact:true})).toBeDisabled();await expect(page.getByLabel("补充上下文",{exact:true})).toHaveValue("Unsaved or unconfirmed draft");
  await submitAgain(page);assert.equal((await requests(page,"PUT")).length,1);assert.equal((await requests(page,"POST")).length,1);
  await page.getByRole("button",{name:"重新加载配置",exact:true}).click();await page.getByRole("button",{name:"确认",exact:true}).click();
  await expect(page.getByLabel("补充上下文",{exact:true})).toHaveValue(outcome==="conflict"?"Original reference":"Unsaved or unconfirmed draft");
  await expect(page.getByRole("button",{name:"保存配置",exact:true})).toBeEnabled();assert.equal((await requests(page,"PUT")).length,1);
},{plan:contextPlan}));

test("validation locks the submitted draft and duplicate form submits cannot launch another request",async()=>withEditor(async page=>{
  await page.evaluate(()=>window.state.holdValidation=true);await save(page);
  await expect(page.getByRole("button",{name:"正在预检处理器…",exact:true})).toBeDisabled();await expect(page.getByLabel("补充上下文",{exact:true})).toBeDisabled();
  await submitAgain(page);assert.equal((await requests(page,"POST")).length,1);assert.equal((await requests(page,"PUT")).length,0);
  await page.evaluate(()=>window.completeValidation());await expect(page.getByText("Agent 配置已保存。",{exact:true})).toBeVisible();assert.equal((await requests(page,"PUT")).length,1);
},{plan:contextPlan}));

test("a malformed validation success cannot silently drop or approve the draft plan",async()=>withEditor(async page=>{
  await page.evaluate(()=>window.state.validationMismatch=true);await save(page);
  await expect(page.getByText(/服务端预检结果与当前草稿不一致/)).toBeVisible();assert.equal((await requests(page,"PUT")).length,0);await expect(page.getByLabel("补充上下文",{exact:true})).toHaveValue("Original reference");
},{plan:contextPlan}));

test("leaving the Agent editor while validation is pending cannot launch a late mutation",async()=>withEditor(async page=>{
  await page.evaluate(()=>window.state.holdValidation=true);await save(page);
  await expect(page.getByRole("button",{name:"正在预检处理器…",exact:true})).toBeDisabled();
  await page.evaluate(async()=>{window.unmountEditor();window.completeValidation();await new Promise(resolve=>setTimeout(resolve,0));});
  assert.equal((await requests(page,"POST")).length,1);assert.equal((await requests(page,"PUT")).length,0);
  assert.deepEqual(await page.evaluate(()=>window.state.saved),[]);
},{plan:contextPlan}));
