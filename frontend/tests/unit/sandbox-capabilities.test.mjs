import {choose as chooseArco,options as selectOptions} from '../arco-select.mjs';
import test from 'node:test';
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import {createServer} from 'vite';
import react from '@vitejs/plugin-react';
import {chromium,expect} from '@playwright/test';

async function withSandbox(run){
 const root=fileURLToPath(new URL('../../',import.meta.url));
 const fixture={name:'sandbox-capabilities-fixture',configureServer(server){server.middlewares.use(async(req,res,next)=>{
  if(req.url!=='/fixture.html')return next();
  const html=await server.transformIndexHtml('/fixture.html',`<!doctype html><div id="root"></div><script type="module">
   import React from 'react';import {createRoot} from 'react-dom/client';import {AgentCapabilitiesAdmin} from '/src/AgentCapabilitiesAdmin.tsx';import {AdminApiError} from '/src/admin-api.ts';
   const schema={type:'object',properties:{code:{type:'string',maxLength:8192}},required:['code'],additionalProperties:false};
   const policy={id:'python',version:'7',image:'python@sha256:'+'a'.repeat(64),runtime:'isolated',timeoutMs:1500,maxOutputBytes:2048};
   const contract={name:'sandbox_execute',version:'1',inputSchema:schema,resultSchema:{type:'object',properties:{exit_code:{type:'integer'},stdout:{type:'string'},isolated:{const:true}},required:['exit_code','stdout','isolated'],additionalProperties:false},contractHash:'frozen-contract',sandboxPolicy:policy};
   const entry=(id,tools=[])=>({enabled:true,definition:{capability:{id,version:'1',agentId:'sandbox-agent'},agentTaskPolicy:{tools}}});
   const entries=[entry('read-only',[{name:'clock_now'}]),entry('existing-sandbox',[contract])];
   window.calls=[];window.pending=[];window.policyAvailable=true;window.unknown=false;window.hold=false;window.denied=false;window.contract=contract;window.published=0;window.agentRevision=3;window.validationFailure=false;window.changeAfterValidation=false;
   window.release=()=>window.pending[0].resolve();
   async function api(path,options={}){
    const method=options.method||'GET',value=options.body?JSON.parse(options.body):null;window.calls.push({path,method,value});
    if(method==='POST'&&path.includes('/validate')){
     if(window.validationFailure)throw new TypeError('validation unavailable');
     const expected=Number(new URL(path,'http://fixture').searchParams.get('expectedAgentRevision'));
     if(expected!==window.agentRevision)throw new AdminApiError(409,'AGENT_REVISION_CONFLICT');
     const checked={agentId:'sandbox-agent',agentRevision:window.agentRevision,processorPlanSha256:'',processorCount:0};
     if(window.changeAfterValidation){window.changeAfterValidation=false;window.agentRevision++;}
     return checked;
    }
    if(method==='POST'){
     if(Number(new URL(path,'http://fixture').searchParams.get('expectedAgentRevision'))!==window.agentRevision)throw new AdminApiError(409,'AGENT_REVISION_CONFLICT');
     if(window.hold)await new Promise(resolve=>window.pending.push({resolve,value}));
     if(window.denied)throw new AdminApiError(403,'SANDBOX_POLICY_DENIED');
     entries.push({enabled:true,definition:value});if(window.unknown){window.unknown=false;throw new TypeError('response lost');}return value;
    }
    if(path.startsWith('/integrations/agent-capabilities'))return path.includes('?')?{items:entries.slice(1),nextCursor:null}:{items:entries.slice(0,1),nextCursor:'next'};
    if(path==='/integrations/sandbox-policies')return{items:window.policyAvailable?[{policy,toolContract:contract}]:[],nextCursor:null};
    if(path==='/agents')return{items:[{id:'sandbox-agent',name:'Sandbox Agent',revision:window.agentRevision,enabled:true,historyTurns:0,allowedTools:['sandbox_execute']},{id:'no-tool',name:'No tool',enabled:true,historyTurns:0,allowedTools:[]},{id:'history',name:'History',enabled:true,historyTurns:1,allowedTools:['sandbox_execute']},{id:'disabled',name:'Disabled',enabled:false,historyTurns:0,allowedTools:['sandbox_execute']}],nextCursor:null};
    if(path.startsWith('/integrations/model-bindings'))return path.includes('?')?{items:[{id:'second-model',name:'Second model',enabled:true}],nextCursor:null}:{items:[{id:'model',name:'Model',enabled:true},{id:'disabled-model',name:'Disabled model',enabled:false}],nextCursor:'models-next'};
    if(path.startsWith('/integrations/execution-profiles'))return{items:[{id:'profile',name:'Profile',enabled:true}],nextCursor:null};
    throw new Error('Unexpected fixture request '+path);
   }
   createRoot(document.getElementById('root')).render(React.createElement(AgentCapabilitiesAdmin,{api,onPublished:()=>window.published++}));
  </script>`);res.writeHead(200,{'Content-Type':'text/html; charset=utf-8'});res.end(html);
 });}};
 const server=await createServer({configFile:false,root,plugins:[react(),fixture],server:{host:'127.0.0.1',port:0},appType:'custom'});let browser;
 try{await server.listen();browser=await chromium.launch({headless:true});const page=await browser.newPage(),errors=[];page.on('pageerror',error=>errors.push(error.message));await page.goto('http://127.0.0.1:'+server.httpServer.address().port+'/fixture.html');await run(page);assert.deepEqual(errors,[]);}finally{await browser?.close();await server.close();}
}
const editor=page=>page.locator('form');
const submit=page=>editor(page).getByRole('button',{name:'发布 Sandbox 能力版本',exact:true});
const posts=page=>page.evaluate(()=>window.calls.filter(call=>call.method==='POST'&&!call.path.includes('/validate')));
async function choose(page){await page.getByRole('button',{name:'发布 Sandbox 基础能力',exact:true}).click();await page.getByLabel('Sandbox 能力 ID',{exact:true}).fill('utility.sandbox');await chooseArco(page.getByLabel('Sandbox 专用 Agent',{exact:true}),'sandbox-agent');await chooseArco(page.getByLabel('Sandbox 策略版本',{exact:true}),'python@7');await expect(submit(page)).toBeEnabled();}

test('Sandbox publication explicitly selects a deployment contract and preserves its exact frozen policy',async()=>withSandbox(async page=>{
 assert.equal(await page.evaluate(()=>window.calls.some(call=>call.path==='/agents')),false);await choose(page);
 assert.deepEqual((await selectOptions(page.getByRole('combobox',{name:'Sandbox 专用 Agent',exact:true}))).map(x=>x.text),['请选择已授权 Agent','Sandbox Agent · sandbox-agent']);
 assert.equal((await posts(page)).length,0);await expect(editor(page).getByText(/128 MiB 内存/)).toBeVisible();
 await page.getByLabel('Sandbox 输入 JSON Schema',{exact:true}).fill('{bad');await submit(page).click();await expect(editor(page).getByRole('alert')).toHaveText('Sandbox 输入 Schema不是有效 JSON。');assert.equal((await posts(page)).length,0);
 await page.getByLabel('Sandbox 输入 JSON Schema',{exact:true}).fill('[]');await submit(page).click();await expect(editor(page).getByRole('alert')).toContainText('type 为 object');
 await page.getByLabel('Sandbox 输入 JSON Schema',{exact:true}).fill('{"type":"object"}');await page.getByRole('button',{name:'加载更多 Sandbox Provider 绑定',exact:true}).click();await chooseArco(page.getByLabel('Sandbox Provider 绑定',{exact:true}),'second-model');await chooseArco(page.getByLabel('Sandbox 执行配置',{exact:true}),'profile');
 await submit(page).click();await expect(editor(page).getByRole('status')).toContainText('已发布 utility.sandbox@1');const mutations=await posts(page);assert.equal(mutations.length,1);assert.equal(mutations[0].path,'/integrations/agent-capabilities?expectedAgentRevision=3');assert.equal(await page.evaluate(()=>window.calls.filter(call=>call.method==='POST'&&call.path.includes('/validate')).length),1);assert.deepEqual(mutations[0].value.agentTaskPolicy,{tools:[await page.evaluate(()=>window.contract)]});
 assert.equal(mutations[0].value.capability.modelBindingId,'second-model');assert.equal(mutations[0].value.capability.executionProfileId,'profile');assert.equal(mutations[0].value.capability.agentId,'sandbox-agent');await expect(submit(page)).toBeDisabled();assert.equal(await page.evaluate(()=>window.published),1);
 const paths=await page.evaluate(()=>window.calls.map(call=>call.path));assert.ok(paths.every(path=>!path.includes('/keys')&&!path.includes('/tasks')&&!path.includes('/execution-trials')));
}));

test('unknown publication freezes the draft until explicit review without automatic execution or another version',async()=>withSandbox(async page=>{
 await choose(page);await page.evaluate(()=>window.unknown=true);await submit(page).click();await expect(editor(page).getByRole('alert')).toContainText('发布结果未知');await expect(page.getByLabel('Sandbox 能力版本',{exact:true})).toBeDisabled();await expect(submit(page)).toBeDisabled();
 await page.getByRole('button',{name:'刷新工具能力记录',exact:true}).click();await page.getByRole('button',{name:'加载更多工具能力记录',exact:true}).click();await expect(page.locator('code',{hasText:'utility.sandbox@1'})).toBeVisible();assert.equal((await posts(page)).length,1);
 await page.getByRole('button',{name:'已核对发布记录，继续编辑',exact:true}).click();await expect(page.getByLabel('Sandbox 能力版本',{exact:true})).toHaveValue('1');await expect(page.getByLabel('Sandbox 能力版本',{exact:true})).toBeEnabled();assert.equal((await posts(page)).length,1);
}));

test('missing or withdrawn policies leave no editable policy fallback and stop publication',async()=>withSandbox(async page=>{
 await page.evaluate(()=>window.policyAvailable=false);await page.getByRole('button',{name:'发布 Sandbox 基础能力',exact:true}).click();await expect(editor(page).getByRole('status')).toContainText('没有可发布的沙箱策略');await expect(submit(page)).toBeDisabled();assert.equal((await selectOptions(page.getByRole('combobox',{name:'Sandbox 策略版本',exact:true}))).length,1);
 await page.evaluate(()=>window.policyAvailable=true);await page.getByRole('button',{name:'刷新 Sandbox 发布配置',exact:true}).click();await page.getByLabel('Sandbox 能力 ID',{exact:true}).fill('utility.sandbox');await chooseArco(page.getByLabel('Sandbox 专用 Agent',{exact:true}),'sandbox-agent');await chooseArco(page.getByLabel('Sandbox 策略版本',{exact:true}),'python@7');await expect(submit(page)).toBeEnabled();
 await page.evaluate(()=>window.policyAvailable=false);await page.getByRole('button',{name:'刷新 Sandbox 发布配置',exact:true}).click();await expect(page.getByRole('combobox',{name:'Sandbox 策略版本',exact:true})).toHaveAttribute('data-value','');await expect(submit(page)).toBeDisabled();assert.equal((await posts(page)).length,0);
}));

test('pending publication locks configuration and a known policy rejection preserves the same editable version',async()=>withSandbox(async page=>{
 await choose(page);await page.evaluate(()=>{window.hold=true;window.denied=true;});await submit(page).click();await expect.poll(()=>page.evaluate(()=>window.pending.length)).toBe(1);await expect(page.getByLabel('Sandbox 策略版本',{exact:true})).toBeDisabled();await expect(page.getByRole('button',{name:'刷新 Sandbox 发布配置',exact:true})).toBeDisabled();
 await page.evaluate(()=>window.release());await expect(editor(page).getByRole('alert')).toContainText('沙箱策略已不可用');await expect(page.getByLabel('Sandbox 能力版本',{exact:true})).toHaveValue('1');await expect(submit(page)).toBeEnabled();assert.equal((await posts(page)).length,1);
}));


test('validation transport failure never publishes or freezes the editable draft as an unknown mutation',async()=>withSandbox(async page=>{
 await choose(page);await page.evaluate(()=>window.validationFailure=true);await submit(page).click();await expect(editor(page).getByRole('alert')).toBeVisible();
 await expect(editor(page).getByRole('alert')).not.toContainText('发布结果未知');await expect(submit(page)).toBeEnabled();assert.equal((await posts(page)).length,0);
 await page.evaluate(()=>window.validationFailure=false);await submit(page).click();await expect(editor(page).getByRole('status')).toContainText('已发布 utility.sandbox@1');assert.equal((await posts(page)).length,1);
}));

test('agent revision drift between validation and publication requires an explicit configuration refresh',async()=>withSandbox(async page=>{
 await choose(page);await page.evaluate(()=>window.changeAfterValidation=true);await submit(page).click();await expect(editor(page).getByRole('alert')).toContainText('Agent 配置已变化');
 assert.equal(await page.evaluate(()=>window.published),0);assert.equal((await posts(page)).length,1);
 await page.getByRole('button',{name:'刷新 Sandbox 发布配置',exact:true}).click();await chooseArco(page.getByLabel('Sandbox 策略版本',{exact:true}),'python@7');await submit(page).click();
 await expect(editor(page).getByRole('status')).toContainText('使用 Agent 版本 4');const mutations=await posts(page);assert.equal(mutations.length,2);assert.equal(mutations[1].path,'/integrations/agent-capabilities?expectedAgentRevision=4');
}));
