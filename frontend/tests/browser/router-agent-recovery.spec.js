import {test,expect} from '@playwright/test';
import {createServer} from 'vite';
import config from '../../vite.config.ts';
let server,origin;
const gapId='aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa';
const session='11111111-1111-4111-8111-111111111111';
const run='bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb';
const choice={id:'reviewer',name:'审查助手',revision:3,modelBindingId:'@deployment',tools:['clock_now'],eligible:true};
const view=()=>({gapId,revision:0,status:'OPEN',requirementText:'审查测试数据',sessionId:session,resolution:null,usable:false,reasonCode:'CONFIGURATION_REQUIRED',choices:[choice]});
test.beforeAll(async()=>{
 server=await createServer({...(typeof config==='function'?config({}):config),configFile:false,server:{host:'127.0.0.1',port:0},plugins:[...(typeof config==='function'?config({}):config).plugins,{name:'recovery-test-page',configureServer(s){s.middlewares.use(async(req,res,next)=>{if(!req.url?.startsWith('/recovery-test.html'))return next();res.setHeader('Content-Type','text/html');res.end(await s.transformIndexHtml('/recovery-test.html','<!doctype html><html lang="zh-CN"><div id="root"></div><script type="module" src="/tests/fixtures/router-agent-recovery.tsx"></script></html>'));});}}]});
 await server.listen();origin=`http://127.0.0.1:${server.httpServer.address().port}`;
});
test.afterAll(async()=>{await server?.close();});
async function chat(page,{source='MODEL_UNAVAILABLE',question='自动分派暂时不可用',reasonCode='MODEL_TRANSIENT',empty=false}={}){
 await page.route('**/*',async route=>{const url=new URL(route.request().url());if(url.origin!==origin)return route.abort();return route.fallback();});
 await page.route('**/api/**',r=>r.fulfill({status:404,json:{error:'fixture_only'}}));
 await page.route('**/api/account/tasks/route',r=>r.fulfill({json:{action:'CLARIFY',question,source,reasonCode,agentId:'',sessionId:'',runId:'',confidence:0,callId:''}}));
 await page.route('**/mock/agents',r=>r.fulfill({json:{items:empty?[]:[{id:'default',name:'默认助手'},{id:'reviewer',name:'审查助手'}]}}));
 await page.route('**/api/account/tasks?*',r=>r.fulfill({json:{items:[{run_id:run,session_id:session,agent_id:'default',title:'已有测试任务',status:'RUNNING'}],next_cursor:''}}));
 await page.route('**/mock/sessions',r=>r.fulfill({json:{session_id:'22222222-2222-4222-8222-222222222222',agent_id:r.request().postDataJSON().agentId}}));
 await page.route('**/mock/commands',r=>r.fulfill({json:{accepted:true}}));
 await page.goto(origin+'/recovery-test.html');await expect(page.locator('#status')).toContainText('已连接');
}
for(const source of ['MODEL_UNAVAILABLE','MODEL_TIMEOUT','MODEL_RATE_LIMIT','MODEL_INVALID','MODEL_CONFIG','MODEL'])test(`real chat preserves draft for ${source}, manual Agent bypasses advisor`,async({page})=>{
 await chat(page,{source});let advisor=0,commands=0,creations=0;
 page.on('request',r=>{if(r.url().endsWith('/route'))advisor++;if(r.url().endsWith('/mock/commands'))commands++;if(r.url().endsWith('/mock/sessions'))creations++;});
 await page.locator('#text').fill('committer question is test data');await page.locator('#send').click();await expect(page.getByText('自动分派暂时不可用',{exact:true})).toBeVisible();
 await expect(page.locator('#text')).toHaveValue('committer question is test data');
 if(['MODEL_UNAVAILABLE','MODEL_TIMEOUT','MODEL_RATE_LIMIT','MODEL_INVALID'].includes(source))await expect(page.getByRole('button',{name:'为这个需求起草 Agent'})).toHaveCount(0);
 await page.locator('#routing-target').selectOption('agent:reviewer');await page.locator('#routing-target').focus();await page.keyboard.press('Tab');
 await page.locator('#send').click();await expect.poll(()=>commands).toBe(1);expect(advisor).toBe(1);expect(creations).toBe(1);await expect(page.locator('#text')).toHaveValue('');
});
test('no eligible targets shows a precise configuration route without an automatic retry',async({page})=>{
 await chat(page,{source:'NONE',reasonCode:'NO_AUTHORIZED_TARGET',empty:true});await page.getByRole('button',{name:'刷新 Agent 与任务'}).click();
 await expect(page.getByText('当前没有已授权且启用的 Agent。',{exact:false})).toBeVisible();await expect(page.getByRole('link',{name:'打开管理后台'})).toHaveAttribute('href','/admin/');
});
test('double send and disconnected pending delivery enqueue exactly one command',async({page})=>{
 await chat(page);await page.locator('#routing-target').selectOption('current');let commands=[];
 let release;const held=new Promise(r=>release=r);await page.route('**/mock/commands',async r=>{commands.push(r.request().postDataJSON());await held;r.fulfill({status:503,json:{error:'transport unavailable'}});});
 await page.locator('#text').fill('preserve one durable command');await page.locator('#send').dblclick();release();
 await expect.poll(()=>commands.length).toBe(1);await expect.poll(()=>page.evaluate(()=>window.fixture.controller.getSnapshot().routingSubmitting)).toBe(false);await page.evaluate(()=>window.fixture.controller.submitRoutedText('preserve one durable command',{action:'CURRENT'}));
 expect(commands).toHaveLength(1);const pending=await page.evaluate(()=>window.fixture.state.pending);expect(pending).toHaveLength(1);expect(pending[0].command_id).toBe(commands[0].command_id);
});
test('manual continue and stop use existing task actions and errors never create a new task',async({page})=>{
 await chat(page);await page.route(`**/runs/${run}/*`,r=>r.fulfill({json:{id:run,actions:['supplement','stop']}}));
 await page.getByRole('button',{name:'刷新 Agent 与任务'}).click();await page.locator('#routing-target').selectOption(`task:${run}`);await page.locator('#text').fill('supplement existing task');let creations=0,commands=[];
 page.on('request',r=>{if(r.url().endsWith('/mock/sessions'))creations++;if(r.url().endsWith('/mock/commands'))commands.push(r.postDataJSON());});
 await page.locator('#send').click();await expect.poll(()=>commands.length).toBe(1);expect(commands[0]).toMatchObject({type:'text.submit',text:'supplement existing task'});expect(creations).toBe(0);
 await page.getByLabel('任务操作',{exact:true}).selectOption('STOP_TASK');await page.locator('#text').fill('stop request');page.once('dialog',d=>d.accept());await page.locator('#send').click();await expect.poll(()=>commands.length).toBe(2);expect(commands[1]).toMatchObject({type:'interrupt',run_id:run});await expect(page.locator('#text')).toHaveValue('stop request');
 await page.route(`**/runs/${run}/*`,r=>r.fulfill({status:403,json:{error:'not allowed'}}));page.once('dialog',d=>d.accept());await page.locator('#send').click();await expect(page.getByText('任务状态或权限已变化，请刷新详情',{exact:true})).toBeVisible();expect(creations).toBe(0);expect(commands).toHaveLength(2);
});
test('real admin workflow prefills configuration, links with revisions, then verifies resolution',async({page})=>{
 let current=view(),mutations=[],configurations=[];
 await page.route('**/api/admin/console/capability-gaps/**',route=>{
  const req=route.request();if(req.method()==='GET')return route.fulfill({json:current});
  const body=req.postDataJSON();mutations.push({url:req.url(),body,csrf:req.headers()['x-csrf-token']});
  if(req.url().endsWith('/link')){expect(body).toMatchObject({revision:0,agentId:'reviewer',agentRevision:3,requirements:{capability:'审查测试数据',modelBindingId:'@deployment',tools:['clock_now']}});current={...current,revision:1,status:'CONFIGURING',resolution:{agentId:'reviewer',agentRevision:3,requirements:body.requirements},usable:true};}
  else {expect(body).toEqual({revision:1,agentRevision:3});current={...current,revision:2,status:'RESOLVED'};}
  return route.fulfill({json:current});
 });
 await page.goto(origin+'/recovery-test.html?screen=admin');await page.getByLabel('关联 Agent',{exact:true}).selectOption('reviewer');
 await page.getByRole('button',{name:'按需求新建 Agent'}).click();expect(await page.evaluate(()=>window.configDraft)).toMatchObject({capability:'审查测试数据',modelBindingId:'@deployment',tools:['clock_now']});
 await page.getByRole('button',{name:'关联此配置',exact:true}).click();await expect(page.getByRole('button',{name:'验证并解决'})).toBeEnabled();await page.getByRole('button',{name:'验证并解决'}).click();await expect(page.getByRole('status')).toContainText('已解决');expect(mutations).toHaveLength(2);expect(mutations.every(m=>m.csrf==='fixture-csrf')).toBe(true);
});
test('admin conflict and unusable configuration retain the draft and never display resolved',async({page})=>{
 let current={...view(),status:'CONFIGURING',revision:1,resolution:{agentId:'reviewer',agentRevision:3,requirements:{capability:'审查测试数据',modelBindingId:'@deployment',tools:['clock_now']}}};
 await page.route('**/api/admin/console/capability-gaps/**',r=>r.request().method()==='GET'?r.fulfill({json:current}):r.fulfill({status:r.request().url().endsWith('/resolve')?422:409,json:{error:'configuration_changed'}}));
 await page.goto(origin+'/recovery-test.html?screen=admin');await page.getByLabel('所需能力',{exact:true}).fill('keep admin draft');await page.getByRole('button',{name:'关联此配置',exact:true}).click();await expect(page.getByRole('alert')).toContainText('其他管理员修改');await expect(page.getByLabel('所需能力',{exact:true})).toHaveValue('keep admin draft');
 await page.getByRole('button',{name:'验证并解决'}).click();await expect(page.getByRole('alert')).toContainText('配置尚不可用');await expect(page.getByRole('status')).not.toContainText('已解决');
});
test('requester sees own configuration status and a return link without automatic submission',async({page})=>{
 await chat(page);await page.route('**/api/account/tasks/gaps',r=>r.fulfill({json:{items:[{gapId,status:'RESOLVED',requirementText:'original draft'}]}}));await page.route(`**/api/account/tasks/gaps/${gapId}/recovery`,r=>r.fulfill({json:{...view(),status:'RESOLVED',usable:true}}));
 await page.locator('.capability-requests summary').click();await page.getByRole('button',{name:'刷新我的请求'}).click();await page.getByRole('button',{name:'查看可用配置'}).click();await expect(page.getByText('已解决，配置当前可用，可返回对话确认目标后重试。',{exact:true})).toBeVisible();await expect(page.getByRole('link',{name:'返回原对话重试'})).toHaveAttribute('href',`/?recoveryGap=${gapId}`);
});

test('administrator creates a prefilled Agent through the real editor before linking and resolving',async({page})=>{
 const seed={id:'default',revision:0,name:'Default',systemPrompt:'',enabled:true,contextMaxCharacters:16000,historyTurns:10,ragTopK:4,maxInputTokens:16000,maxOutputTokens:2048,maxRunTokens:64000,tools:[],maxToolCalls:8,maxToolRetries:2,updatedAt:0};
 let configs=[seed],current=view(),created;
 await page.route('**/api/admin/console/**',r=>{
  const path=new URL(r.request().url()).pathname.replace('/api/admin/console','');const body=r.request().postData()?r.request().postDataJSON():null;
  if(path==='/agents/validate')return r.fulfill({json:{agentId:body.id,revision:body.revision,processorPlanSha256:null,processorCount:0}});
  if(path==='/agents'&&r.request().method()==='POST'){created={...body,revision:1};configs.push(created);return r.fulfill({json:created});}
  if(path==='/agents')return r.fulfill({json:{items:configs}});
  if(path==='/agents/limits')return r.fulfill({json:{contextMaxCharacters:16000,ragTopK:4,maxInputTokens:16000,maxOutputTokens:2048,maxRunTokens:64000,maxToolCalls:8,maxToolRetries:2}});
  if(path==='/tools')return r.fulfill({json:{items:[{name:'clock_now',version:'1',executor:'MODEL',available:true}]}});
  if(path===`/capability-gaps/${gapId}/configuration`)return r.fulfill({json:{...current,choices:configs.map(c=>({id:c.id,name:c.name,revision:c.revision,modelBindingId:'@deployment',tools:c.tools.map(t=>t.ref.split('@')[0]),eligible:true}))}});
  if(path===`/capability-gaps/${gapId}/link`){expect(created).toBeTruthy();expect(body.agentId).toBe(created.id);current={...current,revision:1,status:'CONFIGURING',resolution:{agentId:created.id,agentRevision:1,requirements:body.requirements},usable:true};return r.fulfill({json:current});}
  if(path===`/capability-gaps/${gapId}/resolve`){current={...current,status:'RESOLVED',revision:2};return r.fulfill({json:current});}
  if(path.startsWith('/agents/'))return r.fulfill({json:configs.find(c=>path===`/agents/${c.id}`)||seed});
  return r.fulfill({json:{items:[],nextCursor:null}});
 });
 await page.goto(origin+'/recovery-test.html?screen=admin&full=1');await page.getByLabel('所需工具',{exact:true}).fill('clock_now');await page.getByRole('button',{name:'按需求新建 Agent'}).click();
 await expect(page.getByRole('heading',{name:'创建新的 Agent'})).toBeVisible();await expect(page.locator('textarea[name="systemPrompt"]')).toHaveValue('审查测试数据');await expect(page.locator('input[name="tools"][value="clock_now@1"]')).toBeChecked();
 await page.locator('input[name="id"]').fill('test-reviewer');await page.locator('#admin-agent-save').click();await expect(page.getByLabel('关联 Agent',{exact:true})).toHaveValue('test-reviewer');
 await page.getByRole('button',{name:'关联此配置',exact:true}).click();await page.getByRole('button',{name:'验证并解决'}).click();await expect(page.getByRole('status')).toContainText('已解决');
});
test('return-to-session recovery restores text and requires an explicit send',async({page})=>{
 await chat(page);
 await page.route(`**/api/account/tasks/gaps/${gapId}/recovery`,r=>r.fulfill({json:{...view(),requirementText:'return original draft',status:'RESOLVED',usable:true}}));
 let submissions=0;page.on('request',r=>{if(r.url().endsWith('/mock/commands'))submissions++;});
 // Direct authorized return link is handled by the actual AccountWorkspace effect.
 await page.goto(origin+`/recovery-test.html?recoveryGap=${gapId}`);
 await expect(page.locator('#text')).toHaveValue('return original draft');expect(submissions).toBe(0);
});
