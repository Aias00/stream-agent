import {test,expect} from '@playwright/test';
import {spawn} from 'node:child_process';
import {writeFileSync,rmSync} from 'node:fs';
import net from 'node:net';
let server,origin;const fixture='frontend/.workbench-test.html';
test.beforeAll(async()=>{
 const socket=net.createServer();await new Promise(r=>socket.listen(0,'127.0.0.1',r));const port=socket.address().port;await new Promise(r=>socket.close(r));origin=`http://127.0.0.1:${port}`;
 writeFileSync(fixture,`<html><body><div id="root"></div><script type="module">import React from 'react';import {createRoot} from 'react-dom/client';import {WorkBench} from '/src/WorkBench.tsx';import {AppProviders} from '/src/AppProviders.tsx';import '/src/admin.css';const api=async(path,options)=>{const r=await fetch('/fixture'+path,options);if(!r.ok)throw Error('load failed');return r.json()};createRoot(document.getElementById('root')).render(React.createElement(AppProviders,null,React.createElement(WorkBench,{api,roles:React.createElement("div",null,"Existing Agent configuration")})));</script></body></html>`);
 server=spawn(process.execPath,['node_modules/vite/bin/vite.js','--config','frontend/vite.config.ts','--port',String(port),'--strictPort'],{stdio:'ignore'});await expect.poll(async()=>{try{return(await fetch(origin+'/.workbench-test.html')).status;}catch{return 0;}}).toBe(200);
});
test.afterAll(()=>{server?.kill();rmSync(fixture,{force:true});});
const now=Date.now();
const summary=(id,goal,attention=0)=>({work_id:id,goal,business_tenant:'team',business_subject:'owner',status:'OPEN',revision:1,created_at:now,deadline:now+86400000,attention_count:attention,active_count:0,recovery_status:null});
const detail=(id,goal)=>({id,goal,status:'OPEN',stage:'WAITING_INPUT',revision:1,created_at:now,deadline:now+86400000,recovery:null,inputs:[],executions:[{attempt_id:'attempt',attempt_no:1,task_id:'task',run_status:'COMPLETED',error_code:null,created_at:now}],reports:[{report_id:'report',kind:'READY',summary:'Review complete',created_at:now+1}],attention:[{attention_id:'question',question:'Confirm delivery?',state:'OPEN',created_at:now}],history:[],wakeups:[]});
async function route(page){await page.route('**/fixture/**',async r=>{
 const url=new URL(r.request().url()),path=url.pathname;expect(r.request().method()).toBe('GET');
 let value;
 if(path.endsWith('/tasks'))value={items:[{id:'standalone-task',status:'COMPLETED',capability_id:'Standalone capability',created_at:now,error:null}]};
 else if(path.endsWith('/clients'))value={items:[{id:'alpha',name:'PR reviews',enabled:true},{id:'beta',name:'Food',enabled:true}]};
 else if(path.endsWith('/clients/alpha/work-items'))value={items:[summary('first','Review PR 1',1),summary('second','Review PR 2')],nextCursor:'cursor'};
 else if(path.endsWith('/clients/beta/work-items'))value={items:[summary('food','Menu task')]};
 else if(path.endsWith('/executions/task'))value={execution:{task_id:'task',status:'FAILED',run_status:'COMPLETED',error:'RESULT_SCHEMA_INVALID',result_status:'INVALID',timing:{server_total_ms:2000,server_elapsed_ms:2000,latest_claim_queue_ms:10},usage:{known_total_tokens:123,missing_usage_calls:1,model_calls:2,complete:false},steps:[]},result_available:false,result_omitted:false};
 else value=detail(path.split('/').at(-1),path.endsWith('/first')?'Review PR 1':'Review PR 2');
 await r.fulfill({json:value});
 });await page.goto(origin+'/.workbench-test.html');await page.getByRole('tab',{name:'执行监控',exact:true}).click();}
test('workbench shows loaded counts, attention, execution evidence and scope reset',async({page})=>{
 await route(page);await expect(page.getByText('Standalone capability')).toBeVisible();await expect(page.getByText('统计与筛选仅覆盖已加载的 2 条事项',{exact:false})).toBeVisible();
 await page.getByLabel('筛选工作项').selectOption('ATTENTION');await expect(page.locator('.wb-multica-title')).toHaveCount(1);
 await page.getByRole('button',{name:/Review PR 1/}).click();await expect(page.getByText('Confirm delivery?')).toBeVisible();await page.getByRole('button',{name:'尝试 1 · 已完成'}).click();await expect(page.getByText('RESULT_SCHEMA_INVALID',{exact:false})).toBeVisible();await expect(page.getByText('123（统计未完整）')).toBeVisible();
 await page.getByLabel('工作台应用').selectOption('beta');await expect(page.getByText('Menu task',{exact:true})).toBeVisible();await expect(page.getByText('Confirm delivery?')).toHaveCount(0);
});
test('stale detail response cannot replace the selected work',async({page})=>{
 await route(page);let release;
 await page.route('**/work-items/first',async r=>{await new Promise(resolve=>release=resolve);await r.fulfill({json:detail('first','Old response')}).catch(()=>{});});
 await page.getByRole('button',{name:/Review PR 1/}).click();await expect.poll(()=>Boolean(release)).toBe(true);
 await page.getByRole('button',{name:/Review PR 2/}).click();await expect(page.locator('.wb-detail-heading h2')).toHaveText('Review PR 2');release();await expect(page.locator('.wb-detail-heading h2')).toHaveText('Review PR 2');
});
test('mobile board remains within viewport and filters only loaded data',async({page})=>{
 await page.setViewportSize({width:390,height:844});await route(page);await page.getByRole('button',{name:/Review PR 1/}).click();await expect(page.getByText('Confirm delivery?')).toBeVisible();expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
 await page.getByLabel('搜索工作项').fill('missing');await expect(page.getByText('没有符合条件的工作项。')).toBeVisible();
});
test('reused Multica table supports keyboard column resize and preserves upstream attribution',async({page})=>{
 await route(page);await expect(page.getByRole('img',{name:'Multica',exact:true})).toBeVisible();await expect(page.getByRole('link',{name:'许可声明'})).toHaveAttribute('href',/LICENSE/);
 const header=page.locator('.multica-table th').first();const before=(await header.boundingBox()).width;
 const resize=page.getByRole('separator').first();await resize.focus();await resize.press('ArrowRight');
 await expect.poll(async()=>(await header.boundingBox()).width).toBeGreaterThan(before);
 await page.getByRole('button',{name:'事项 ↕'}).click();await expect(page.locator('.wb-multica-title')).toHaveCount(2);
});

test('single workbench exposes existing role settings and restores bookmarked view',async({page})=>{
 await route(page);await page.getByRole('tab',{name:'角色设定',exact:true}).click();await expect(page.getByText('Existing Agent configuration')).toBeVisible();await expect(page).toHaveURL(/view=roles/);await page.reload();await expect(page.getByText('Existing Agent configuration')).toBeVisible();await expect(page.getByRole('link',{name:'发起对话任务',exact:true})).toHaveAttribute('href','/');await expect(page.getByRole('link',{name:'邮箱与发送设置',exact:true})).toHaveAttribute('href','/settings/mail');await page.getByRole('tab',{name:'执行监控',exact:true}).click();await expect(page.getByLabel('工作台应用')).toBeVisible();
});
