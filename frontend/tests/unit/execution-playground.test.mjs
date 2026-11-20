import {choose as chooseArco,options as selectOptions} from '../arco-select.mjs';
import test from 'node:test';
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import {createServer} from 'vite';
import react from '@vitejs/plugin-react';
import {chromium,expect} from '@playwright/test';

async function withTrials(run){
 const root=fileURLToPath(new URL('../../',import.meta.url));
 const fixture={name:'execution-playground-fixture',configureServer(server){server.middlewares.use(async(req,res,next)=>{
  if(req.url!=='/fixture.html')return next();
  const html=await server.transformIndexHtml('/fixture.html',`<!doctype html><div id="root"></div><script type="module">
   import React from 'react';import {createRoot} from 'react-dom/client';import {ExecutionPlayground} from '/src/ExecutionPlayground.tsx';import {AdminApiError} from '/src/admin-api.ts';
   const scopes=['tasks:create','tasks:read','tasks:cancel','tasks:respond','capabilities:read'];
   const schema={type:'object',properties:{text:{type:'string'}},required:['text'],additionalProperties:false};
   const capabilities=['SINGLE_AGENT','WORKFLOW','MULTI_AGENT'].map((mode,index)=>({id:'cap-'+index,version:'1',mode,inputSchema:schema,resultSchema:schema,limits:{maxTokens:64000}}));
   window.calls=[];window.pending=[];window.tasks={};window.postFailure=false;window.cancelFailure=false;window.holdPosts=false;window.holdReads=false;window.cancelConflict=false;window.readFailures=0;window.interactions={};window.replyReceipts={};window.replyFailure=false;window.replyConflict=false;window.holdInteractionReads=false;window.holdReplies=false;
   const task=(id='task-1',status='RUNNING',revision=1)=>({id,status,revision,mode:'SINGLE_AGENT',capability_id:'cap-0',capability_version:'1',created_at:Date.now(),finished_at:0,nodes:[{id:'result',kind:'TASK',round:0,status:'DISPATCHED',task_id:'child-id'}]});
   window.task=task;window.tasks['history-1']=task('history-1','COMPLETED',3);window.tasks['history-2']=task('history-2','COMPLETED',3);
   window.release=(index,value)=>window.pending[index].resolve(value);
   async function api(path,options={}){
    const url=new URL(path,'http://fixture'),method=options.method||'GET',body=options.body?JSON.parse(options.body):undefined;
    window.calls.push({path,method,body,key:new Headers(options.headers).get('Idempotency-Key'),signal:options.signal});
    const client=url.pathname.split('/')[3],base='/integrations/clients/'+client+'/execution-trials';
    if(url.pathname.endsWith('/keys')){
     const key=(id,rights=scopes)=>({id,clientId:client,scopes:rights,expiresAt:Date.now()+3600000,revoked:false});
     return url.searchParams.has('cursor')?{items:[key(client+'-second')],nextCursor:null}:{items:[key(client+'-key'),key(client+'-read',['tasks:read','capabilities:read']),{...key('expired'),expiresAt:0},{...key('revoked'),revoked:true}],nextCursor:'keys-page-2'};
    }
    if(url.pathname===base+'/capabilities')return url.searchParams.has('cursor')?{items:capabilities.slice(1),nextCursor:null}:{items:[capabilities[0]],nextCursor:'caps-page-2'};
    if(url.pathname===base&&method==='POST'){
     const value=task('task-'+window.calls.filter(c=>c.method==='POST'&&!c.path.includes('/cancel')).length);window.tasks[value.id]=value;
     if(window.holdPosts)return new Promise(resolve=>window.pending.push({resolve,value,signal:options.signal}));
     if(window.postFailure){window.postFailure=false;throw new TypeError('connection lost');}return value;
    }
    const interactionMatch=url.pathname.match(new RegExp('^'+base+'/([^/]+)/interactions/([^/]+)(/responses)?$'));
    if(interactionMatch){
     const [,taskId,interactionId,responsePath]=interactionMatch,value=window.interactions[interactionId];
     if(!responsePath){if(window.holdInteractionReads)return new Promise(resolve=>window.pending.push({resolve,value,signal:options.signal}));return value;}
     const commandKey=new Headers(options.headers).get('Idempotency-Key');
     if(window.replyReceipts[commandKey])return window.replyReceipts[commandKey];
     if(window.replyConflict)throw new AdminApiError(409,'REVISION_CONFLICT');
     const accepted={...value,state:'ANSWERED',revision:value.revision+1,response:body.response};window.interactions[interactionId]=accepted;
     window.tasks[taskId]={...window.tasks[taskId],revision:window.tasks[taskId].revision+1,nodes:window.tasks[taskId].nodes.map(node=>node.interaction_id===interactionId?{...node,status:'COMPLETED'}:node)};
     const receipt={command_id:'response-command',accepted_revision:accepted.revision,interaction:accepted,task:window.tasks[taskId]};window.replyReceipts[commandKey]=receipt;
     if(window.holdReplies)return new Promise(resolve=>window.pending.push({resolve,value:receipt,signal:options.signal}));
     if(window.replyFailure){window.replyFailure=false;throw new TypeError('connection lost');}return receipt;
    }
    if(url.pathname.endsWith('/cancel')){
     if(window.cancelFailure){window.cancelFailure=false;throw new TypeError('connection lost');}
     if(window.cancelConflict)throw new AdminApiError(409,'REVISION_CONFLICT');
     const id=url.pathname.split('/').at(-2);window.tasks[id]=task(id,'CANCELLED',10);return{command_id:'cancel-command',accepted_revision:10,task:window.tasks[id]};
    }
    if(url.pathname===base)return{items:[{id:url.searchParams.has('cursor')?'history-2':'history-1',status:'COMPLETED',mode:'WORKFLOW',revision:3,created_at:Date.now(),finished_at:Date.now()}],nextCursor:url.searchParams.has('cursor')?null:'recent-page-2'};
    if(url.pathname.endsWith('/result'))return{task_id:url.pathname.split('/').at(-2),mode:'SINGLE_AGENT',data:{text:client+' final'}};
    const id=url.pathname.split('/').at(-1);
    if(window.holdReads)return new Promise(resolve=>window.pending.push({resolve,value:window.tasks[id],signal:options.signal}));
    if(window.readFailures>0){window.readFailures--;throw new AdminApiError(429,'RATE_LIMITED');}
    return window.tasks[id]||task(id);
   }
   function App(){const [id,setId]=React.useState('alpha');return React.createElement(React.Fragment,null,React.createElement('button',{onClick:()=>setId('alpha')},'Select Alpha'),React.createElement('button',{onClick:()=>setId('beta')},'Select Beta'),React.createElement(ExecutionPlayground,{key:id,api,client:{id,name:id,revision:1,enabled:true,scopes}}));}
   createRoot(document.getElementById('root')).render(React.createElement(App));
  </script>`);res.writeHead(200,{'Content-Type':'text/html; charset=utf-8'});res.end(html);
 });}};
 const server=await createServer({configFile:false,root,plugins:[react(),fixture],server:{host:'127.0.0.1',port:0},appType:'custom'});let browser;
 try{await server.listen();browser=await chromium.launch({headless:true});const page=await browser.newPage(),errors=[];page.on('pageerror',e=>errors.push(e.message));await page.goto('http://127.0.0.1:'+server.httpServer.address().port+'/fixture.html');await run(page);assert.deepEqual(errors,[]);}finally{await browser?.close();await server.close();}
}
const key=page=>page.getByLabel('试运行凭证 Key ID',{exact:true});
const capability=page=>page.getByLabel('试运行能力版本',{exact:true});
const input=page=>page.getByLabel('试运行输入 JSON',{exact:true});
const submit=page=>page.getByRole('button',{name:'提交试运行',exact:true});
async function choose(page){await chooseArco(key(page),'alpha-key');await chooseArco(capability(page),'cap-0@1');await input(page).fill('{"text":"trial"}');}
const mutations=page=>page.evaluate(()=>window.calls.filter(call=>call.method==='POST'));

test('explicit selection, scoped pagination, input validation and read-only credentials never auto-submit',async()=>withTrials(async page=>{
 await expect(key(page).filter({visible:true})).toHaveAttribute('data-value','');assert.equal((await mutations(page)).length,0);
 assert.deepEqual((await selectOptions(key(page))).map(x=>x.text),['请选择现有有效凭证','alpha-key','alpha-read']);
 await page.getByRole('button',{name:'加载更多试运行凭证',exact:true}).click();assert.equal((await selectOptions(key(page))).filter(x=>x.value==='alpha-second').length,1);
 await choose(page);await page.getByRole('button',{name:'加载更多可试运行能力',exact:true}).click();await chooseArco(capability(page),'cap-2@1');
 await expect(page.getByText('执行模式：MULTI_AGENT',{exact:true})).toBeVisible();assert.equal((await mutations(page)).length,0);
 await input(page).fill('[]');await submit(page).click();await expect(page.getByRole('alert')).toContainText('必须是 JSON 对象');assert.equal((await mutations(page)).length,0);
 await input(page).fill('{bad');await submit(page).click();await expect(page.getByRole('alert')).toContainText('不是有效 JSON');
 await input(page).fill('{"text":"trial"}');await submit(page).click();await expect(page.getByText('RUNNING',{exact:true})).toBeVisible();
 const posts=await mutations(page);assert.equal(posts.length,1);assert.deepEqual(posts[0].body,{capability_id:'cap-2',capability_version:'1',input:{text:'trial'}});assert.ok(posts[0].key);
 await chooseArco(key(page),'alpha-read');await chooseArco(capability(page),'cap-0@1');await expect(submit(page)).toBeDisabled();await expect(page.getByText(/提交试运行需要应用与凭证同时具有/)).toBeVisible();
 await page.getByRole('button',{name:'加载更多近期试运行',exact:true}).click();await page.getByRole('button',{name:'查看试运行 history-2',exact:true}).click();
 await expect(page.getByRole('heading',{name:'试运行最终结果',exact:true})).toBeVisible();await expect(page.getByRole('button',{name:'取消试运行',exact:true})).toBeDisabled();
 const paths=await page.evaluate(()=>window.calls.map(call=>call.path));assert.ok(paths.some(path=>path.includes('key_id=alpha-key&limit=100&cursor=caps-page-2')));assert.ok(paths.some(path=>path.includes('key_id=alpha-read&limit=20&cursor=recent-page-2')));assert.ok(paths.every(path=>!path.includes('/events')&&!path.includes('/api/v3')));
}));

test('unknown create results retry the frozen request and stale capability/key/application responses are discarded',async()=>withTrials(async page=>{
 await choose(page);await page.evaluate(()=>window.postFailure=true);await submit(page).click();await expect(page.getByRole('alert')).toContainText('提交结果未知');await expect(input(page)).toBeDisabled();
 await page.getByRole('button',{name:'重试原试运行',exact:true}).click();await expect(page.getByText('RUNNING',{exact:true})).toBeVisible();
 const posts=await mutations(page);assert.equal(posts.length,2);assert.deepEqual(posts[0].body,posts[1].body);assert.equal(posts[0].key,posts[1].key);
 await page.getByRole('button',{name:'准备新的试运行',exact:true}).click();await page.evaluate(()=>window.holdPosts=true);await submit(page).click();await expect.poll(()=>page.evaluate(()=>window.pending.length)).toBe(1);
 await page.getByRole('button',{name:'加载更多可试运行能力',exact:true}).click();await chooseArco(capability(page),'cap-1@1');await input(page).fill('{"text":"new draft"}');await page.evaluate(()=>window.release(0,window.pending[0].value));
 await expect(input(page)).toHaveValue('{"text":"new draft"}');await expect(page.getByRole('heading',{name:'试运行任务',exact:true})).toHaveCount(0);
 await submit(page).click();await expect.poll(()=>page.evaluate(()=>window.pending.length)).toBe(2);await chooseArco(key(page),'alpha-read');await page.evaluate(()=>window.release(1,window.pending[1].value));await expect(page.getByRole('heading',{name:'试运行任务',exact:true})).toHaveCount(0);
 await page.evaluate(()=>window.holdReads=true);await page.getByRole('button',{name:'查看试运行 history-1',exact:true}).click();await expect.poll(()=>page.evaluate(()=>window.pending.length)).toBe(3);
 await page.getByRole('button',{name:'Select Beta',exact:true}).click();await chooseArco(key(page),'beta-key');await page.evaluate(()=>window.release(2,window.pending[2].value));
 await expect(page.getByRole('heading',{name:'试运行任务',exact:true})).toHaveCount(0);await expect(page.getByRole('heading',{name:'试运行最终结果',exact:true})).toHaveCount(0);
}));

test('unknown cancellation keeps original CAS revision even after a refresh and known conflicts get trial wording',async()=>withTrials(async page=>{
 await choose(page);await submit(page).click();await expect(page.getByText('RUNNING',{exact:true})).toBeVisible();await page.evaluate(()=>window.cancelFailure=true);
 await page.getByRole('button',{name:'取消试运行',exact:true}).click();await expect(page.getByRole('alert')).toContainText('取消结果未知');
 await page.evaluate(()=>window.tasks['task-1'].revision=8);await page.getByRole('button',{name:'刷新试运行任务',exact:true}).click();await expect(page.getByText(/revision 8/)).toBeVisible();
 await page.getByRole('button',{name:'重试原取消请求',exact:true}).click();await expect(page.getByText('CANCELLED',{exact:true})).toBeVisible();const calls=(await mutations(page)).filter(call=>call.path.includes('/cancel'));assert.equal(calls.length,2);assert.equal(calls[0].key,calls[1].key);assert.deepEqual(calls[0].body,calls[1].body);assert.equal(calls[0].body.expected_revision,1);
 await page.getByRole('button',{name:'准备新的试运行',exact:true}).click();await submit(page).click();await expect(page.getByText('RUNNING',{exact:true})).toBeVisible();await page.evaluate(()=>window.cancelConflict=true);await page.getByRole('button',{name:'取消试运行',exact:true}).click();await expect(page.getByRole('alert')).toHaveText('任务状态已变化，请刷新任务后再次明确取消。');
}));

test('polling pauses while hidden, resumes reads only, stops at terminal, and reopening the same history task refreshes',async()=>withTrials(async page=>{
 await choose(page);await page.clock.install();await submit(page).click();await expect(page.getByText('RUNNING',{exact:true})).toBeVisible();
 const reads=()=>page.evaluate(()=>window.calls.filter(call=>call.method==='GET'&&/execution-trials\/task-1\?/.test(call.path)).length);
 const before=await reads();await page.evaluate(()=>{Object.defineProperty(document,'hidden',{configurable:true,value:true});document.dispatchEvent(new Event('visibilitychange'));});await page.clock.fastForward(10000);assert.equal(await reads(),before);
 await page.evaluate(()=>{Object.defineProperty(document,'hidden',{configurable:true,value:false});document.dispatchEvent(new Event('visibilitychange'));});await expect.poll(reads).toBe(before+1);
 await page.evaluate(()=>window.tasks['task-1']=window.task('task-1','COMPLETED',9));await page.clock.fastForward(2500);await expect(page.getByRole('heading',{name:'试运行最终结果',exact:true})).toBeVisible();
 const terminalReads=await reads();await page.clock.fastForward(10000);assert.equal(await reads(),terminalReads);assert.equal((await mutations(page)).length,1);
 await page.getByRole('button',{name:'查看试运行 history-1',exact:true}).click();await expect(page.getByRole('heading',{name:'试运行最终结果',exact:true})).toBeVisible();
 const count=await page.evaluate(()=>window.calls.filter(call=>call.path.includes('/history-1?')).length);await page.getByRole('button',{name:'查看试运行 history-1',exact:true}).click();await expect.poll(()=>page.evaluate(()=>window.calls.filter(call=>call.path.includes('/history-1?')).length)).toBe(count+1);
}));


test('transient read failures back off in one loop and successful reads restore the normal interval',async()=>withTrials(async page=>{
 await choose(page);await page.clock.install();await page.evaluate(()=>window.readFailures=2);await submit(page).click();await expect(page.getByRole('alert')).toHaveText('应用请求频率已达上限，请稍后重试。');
 const reads=()=>page.evaluate(()=>window.calls.filter(call=>call.method==='GET'&&/execution-trials\/task-1\?/.test(call.path)).length);
 assert.equal(await reads(),1);await page.clock.fastForward(2000);assert.equal(await reads(),1);await page.clock.fastForward(2000);await expect.poll(reads).toBe(2);
 await page.clock.fastForward(4000);assert.equal(await reads(),2);await page.clock.fastForward(4000);await expect.poll(reads).toBe(3);await expect(page.getByRole('alert')).toHaveCount(0);
 await page.clock.fastForward(2000);await expect.poll(reads).toBe(4);assert.equal((await mutations(page)).length,1);
}));

test('expanded workflow sources and conditional skips are visible without changing legacy nodes or task commands',async()=>withTrials(async page=>{
 await choose(page);await submit(page).click();await expect(page.getByText('RUNNING',{exact:true})).toBeVisible();
 await expect(page.getByText('result · TASK · 第 0 轮 · DISPATCHED · child-id',{exact:true})).toBeVisible();
 await page.evaluate(()=>{window.tasks['task-1']={...window.tasks['task-1'],revision:4,nodes:[
  {id:'result',kind:'TASK',round:0,status:'DISPATCHED',task_id:'child-id'},
  {id:'branch_fallback',kind:'TASK',round:0,status:'SKIPPED',task_id:null,source_path:'review/fallback',skip_reason:'CONDITION_FALSE'},
  {id:'nested_analyze',kind:'TASK',round:0,status:'COMPLETED',task_id:'nested-child',source_path:'review/analyze'}
 ]};});
 await page.getByRole('button',{name:'刷新试运行任务',exact:true}).click();
 await expect(page.getByText('result · TASK · 第 0 轮 · DISPATCHED · child-id',{exact:true})).toBeVisible();
 await expect(page.getByText('branch_fallback · TASK · 第 0 轮 · SKIPPED · 来源：review/fallback · 条件未满足，已跳过',{exact:true})).toBeVisible();
 await expect(page.getByText('nested_analyze · TASK · 第 0 轮 · COMPLETED · nested-child · 来源：review/analyze',{exact:true})).toBeVisible();
 const calls=await mutations(page);assert.equal(calls.length,1);assert.deepEqual(calls[0].body,{capability_id:'cap-0',capability_version:'1',input:{text:'trial'}});
 assert.ok((await page.evaluate(()=>window.calls.map(call=>call.path))).every(path=>!path.includes('/nested-child')&&!path.includes('/interactions')));
}));

async function humanTask(page,id='task-1'){
 await page.evaluate(id=>{
  window.interactions['interaction-1']={id:'interaction-1',task_id:id,node_id:'confirm',state:'PENDING',revision:1,title:'确认菜单',request:{menu:'请确认菜谱'},request_hash:'a'.repeat(64),response_schema:{type:'object',properties:{approved:{type:'boolean'}},required:['approved'],additionalProperties:false},expires_at:Date.now()+86400000};
  window.tasks[id]={...window.tasks[id],status:'RUNNING',revision:4,nodes:[{id:'confirm',kind:'HUMAN_INPUT',round:0,status:'AWAITING_INPUT',task_id:null,source_path:'menu/confirm',interaction_id:'interaction-1',interaction_expires_at:Date.now()+86400000}]};
 },id);
}
const answer=page=>page.getByLabel('人工回答 JSON · confirm',{exact:true});
const answerSubmit=page=>page.getByRole('button',{name:'提交人工回答',exact:true});
const answerCalls=page=>page.evaluate(()=>window.calls.filter(call=>call.path.includes('/responses')&&call.method==='POST'));

test('human input loads private details only explicitly and submits a bounded scoped answer',async()=>withTrials(async page=>{
 await choose(page);await submit(page).click();await humanTask(page);await page.getByRole('button',{name:'刷新试运行任务',exact:true}).click();
 await expect(page.getByText(/等待人工输入/)).toBeVisible();assert.equal(await page.evaluate(()=>window.calls.filter(call=>call.path.includes('/interactions')).length),0);
 await page.getByRole('button',{name:'查看人工输入 confirm',exact:true}).click();await expect(page.getByRole('heading',{name:'确认菜单',exact:true})).toBeVisible();
 await page.getByText('人工输入请求',{exact:true}).click();await expect(page.getByText(/请确认菜谱/)).toBeVisible();
 await answer(page).fill('[]');await answerSubmit(page).click();await expect(page.getByRole('alert')).toContainText('人工回答必须是 JSON 对象');assert.equal((await answerCalls(page)).length,0);
 await answer(page).fill(JSON.stringify({text:'x'.repeat(4001)}));await answerSubmit(page).click();await expect(page.getByRole('alert')).toContainText('4000 字符');assert.equal((await answerCalls(page)).length,0);
 await answer(page).fill('{"approved":true}');await answerSubmit(page).click();await expect(page.getByText('人工回答已确认，任务将按已发布流程继续。',{exact:true})).toBeVisible();await expect(answerSubmit(page)).toBeDisabled();
 const [call]=await answerCalls(page);assert.deepEqual(call.body,{expected_revision:1,request_hash:'a'.repeat(64),response:{approved:true}});assert.ok(call.key);assert.ok(call.path.endsWith('/interaction-1/responses?key_id=alpha-key'));
 assert.equal(await page.evaluate(()=>localStorage.length),0);assert.ok((await page.evaluate(()=>window.calls.map(call=>call.path))).every(path=>!path.startsWith('/api/v3')));
}));

test('unknown human answers keep the original request even after readback and newer task state',async()=>withTrials(async page=>{
 await choose(page);await submit(page).click();await humanTask(page);await page.getByRole('button',{name:'刷新试运行任务',exact:true}).click();await page.getByRole('button',{name:'查看人工输入 confirm',exact:true}).click();
 await answer(page).fill('{"approved":true}');await page.evaluate(()=>window.replyFailure=true);await answerSubmit(page).click();await expect(page.getByRole('alert')).toContainText('回答结果未知');await expect(answer(page)).toBeDisabled();
 await page.getByRole('button',{name:'刷新人工输入',exact:true}).click();await expect(page.getByText('交互状态：ANSWERED · revision 2',{exact:true})).toBeVisible();
 await page.evaluate(()=>{window.tasks['task-1'].status='CANCELLED';window.tasks['task-1'].revision=20;});await page.getByRole('button',{name:'刷新试运行任务',exact:true}).click();
 await page.getByRole('button',{name:'重试原人工回答',exact:true}).click();await expect(page.getByText('人工回答已确认，任务将按已发布流程继续。',{exact:true})).toBeVisible();
 const calls=await answerCalls(page);assert.equal(calls.length,2);assert.equal(calls[0].key,calls[1].key);assert.deepEqual(calls[0].body,calls[1].body);await expect(page.getByText('CANCELLED',{exact:true})).toBeVisible();await expect(page.getByText(/revision 20/)).toBeVisible();
}));

test('human response conflicts preserve the draft and require an explicit refresh before a new command',async()=>withTrials(async page=>{
 await choose(page);await submit(page).click();await humanTask(page);await page.getByRole('button',{name:'刷新试运行任务',exact:true}).click();await page.getByRole('button',{name:'查看人工输入 confirm',exact:true}).click();
 await answer(page).fill('{"approved":false}');await page.evaluate(()=>window.replyConflict=true);await answerSubmit(page).click();await expect(page.getByRole('alert')).toContainText('请刷新人工输入后核对');await expect(answerSubmit(page)).toBeDisabled();await expect(answer(page)).toHaveValue('{"approved":false}');
 await page.evaluate(()=>{window.replyConflict=false;window.interactions['interaction-1'].revision=3;window.interactions['interaction-1'].request_hash='b'.repeat(64);});await page.getByRole('button',{name:'刷新人工输入',exact:true}).click();await expect(answerSubmit(page)).toBeEnabled();await answerSubmit(page).click();
 const calls=await answerCalls(page);assert.equal(calls.length,2);assert.notEqual(calls[0].key,calls[1].key);assert.equal(calls[1].body.expected_revision,3);assert.equal(calls[1].body.request_hash,'b'.repeat(64));assert.deepEqual(calls[1].body.response,{approved:false});
}));

test('human details honor read-only credentials and discard responses after changing application or task',async()=>withTrials(async page=>{
 await humanTask(page,'history-1');await chooseArco(key(page),'alpha-read');await page.getByRole('button',{name:'查看试运行 history-1',exact:true}).click();await page.getByRole('button',{name:'查看人工输入 confirm',exact:true}).click();
 await expect(page.getByText('所选应用或凭证没有 tasks:respond，只能查看交互。',{exact:true})).toBeVisible();await expect(answerSubmit(page)).toBeDisabled();assert.equal((await answerCalls(page)).length,0);
 await chooseArco(key(page),'alpha-key');await page.getByRole('button',{name:'查看试运行 history-1',exact:true}).click();await page.evaluate(()=>window.holdInteractionReads=true);await page.getByRole('button',{name:'查看人工输入 confirm',exact:true}).click();await expect.poll(()=>page.evaluate(()=>window.pending.length)).toBe(1);
 await page.getByRole('button',{name:'加载更多近期试运行',exact:true}).click();await page.getByRole('button',{name:'查看试运行 history-2',exact:true}).click();await page.evaluate(()=>window.release(0,window.pending[0].value));await expect(page.getByRole('heading',{name:'确认菜单',exact:true})).toHaveCount(0);
 await page.evaluate(()=>window.holdInteractionReads=false);await page.getByRole('button',{name:'查看试运行 history-1',exact:true}).click();await page.getByRole('button',{name:'查看人工输入 confirm',exact:true}).click();await answer(page).fill('{"approved":true}');await page.evaluate(()=>window.holdReplies=true);await answerSubmit(page).click();await expect.poll(()=>page.evaluate(()=>window.pending.length)).toBe(2);
 await page.getByRole('button',{name:'Select Beta',exact:true}).click();await chooseArco(key(page),'beta-key');await page.evaluate(()=>window.release(1,window.pending[1].value));await expect(page.getByRole('heading',{name:'确认菜单',exact:true})).toHaveCount(0);await expect(page.getByText('人工回答已确认，任务将按已发布流程继续。',{exact:true})).toHaveCount(0);
}));
