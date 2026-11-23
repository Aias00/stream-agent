import {test,expect} from '@playwright/test';
import {spawn} from 'node:child_process';
import {writeFileSync,rmSync} from 'node:fs';
import net from 'node:net';
let server,origin;const fixture='.review-readonly-status.html';
test.beforeAll(async()=>{
 const socket=net.createServer();await new Promise(r=>socket.listen(0,'127.0.0.1',r));const port=socket.address().port;await new Promise(r=>socket.close(r));origin=`http://127.0.0.1:${port}`;
 writeFileSync(fixture,`<div id="root"></div><script type="module">
 import React from 'react';import{createRoot}from'react-dom/client';import{AppProviders}from'/src/AppProviders.tsx';import Workspace from '/src/JavaReviewWorkspace.tsx';
 window.calls=[];window.pending={};window.hold='';const secret='injected-secret-/private/token-body';
 const recon=status=>({status,attempts:2,next_check_at:status==='PENDING'?1700000010000:0,code:secret,hold_code:secret,summary:secret});
 const projection=(supersession={},preparation={},operations=[])=>({supersession,preparation,reconciliation:{states:[...new Set(operations.map(o=>o.status))],operations}});
 const events=[
 {event_id:'super',item_number:1,state:'SUPERSEDED',read_only_status:projection({code:'NEWER_EVIDENCE',summary:secret})},
 {event_id:'retry',item_number:2,state:'PENDING',read_only_status:projection({},{status:'RETRY',active:true,attempts:3,next_retry_at:1700000010000,code:secret,summary:secret})},
 {event_id:'held',item_number:3,state:'PREPARATION_HELD',read_only_status:projection({},{status:'HELD',active:true,attempts:4,next_retry_at:0,code:'REVIEW_SOURCE_PATH_UNSAFE',summary:secret})},
 {event_id:'ready',item_number:4,state:'DONE',read_only_status:projection({},{status:'READY',active:false,attempts:4,next_retry_at:0,code:secret,summary:secret})},
 {event_id:'multi',item_number:5,state:'UNKNOWN',read_only_status:projection({}, {},['PENDING','HELD','EXHAUSTED','RECONCILED'].map((s,i)=>({...recon(s),delivery_id:'d'+i})))},
 {event_id:'none',item_number:6,state:'PENDING',read_only_status:projection()},
 {event_id:'inconclusive',item_number:7,state:'DONE',read_only_status:{...projection(),continuation:{status:'COOLDOWN',cause:'CODE_RESOURCE_BLOCKED',action:'WAIT_FOR_COOLDOWN',same_head_attempts:1,same_head_limit:2,next_eligible_at:1700000010000}}}].map(e=>({...e,kind:'PR',task_id:'',created_at:1700000000000,execution:{}}));
 const api=async(path,options)=>{
 window.calls.push([path,options?.method||'GET']);let result;
 if(path==='/reviews')result={repositories:['scope','other'].map((scope_key,i)=>({scope_key,repository:i?'other/repo':'fixture/review',client_id:'client',business_tenant:'tenant',business_subject:'subject',owner:'JAVA',epoch:1}))};
 else if(path==='/reviews/execution')result={enabled:false};
 else if(path.startsWith('/reviews/events?')){const q=new URL(path,location.origin).searchParams;let items=events;
 if(q.get('scope')==='other')items=[{...events[5],event_id:'other',item_number:99}];
 if(q.get('preparation'))items=items.filter(e=>e.read_only_status.preparation.status===q.get('preparation'));
 if(q.get('supersession'))items=items.filter(e=>e.read_only_status.supersession.code===q.get('supersession'));
 if(q.get('reconciliation'))items=items.filter(e=>e.read_only_status.reconciliation.states.includes(q.get('reconciliation')));
 if(q.get('continuation')==='OPEN')items=items.filter(e=>e.read_only_status.continuation?.status);
 if(q.get('state'))items=items.filter(e=>e.state===q.get('state'));
 result={items:q.has('before')?[{...(q.get('continuation')==='OPEN'?events[6]:events[5]),event_id:'older',item_number:77}]:items,next_before:q.has('before')?0:100};}
 else if(path.startsWith('/reviews/events/')){const id=path.split('/')[3].split('?')[0],event=events.find(e=>e.event_id===id)||events[0];result={...event,snapshot_json:'{}',result_json:'{}',runtime_policy:[],audit:[],work:[],historical_rows:[],deliveries:event.event_id==='multi'?['PENDING','HELD','EXHAUSTED','RECONCILED',null].map((s,i)=>({delivery_id:'d'+i,state:'UNKNOWN',action:'COMMENT',reconciliation:s?recon(s):{}})):[]};}
 else throw Error('unexpected fixture read '+path);
 if(window.hold&&path.includes(window.hold)){const key=window.hold;window.hold='';await new Promise(resolve=>window.pending[key]=resolve);delete window.pending[key];}
 return result;};createRoot(document.getElementById('root')).render(React.createElement(AppProviders,null,React.createElement(Workspace,{api})));
 </script>`);
 server=spawn(process.execPath,['node_modules/vite/bin/vite.js','--config','vite.config.ts','--host','127.0.0.1','--port',String(port),'--strictPort'],{stdio:'ignore'});
 await expect.poll(async()=>{try{return(await fetch(origin+'/'+fixture)).status}catch{return 0}}).toBe(200);
});
test.afterAll(()=>{server?.kill();rmSync(fixture,{force:true});});
async function start(page,width=1440){await page.setViewportSize({width,height:1000});await page.goto(origin+'/'+fixture);await expect(page.getByRole('row').filter({hasText:'PR #1'})).toBeVisible();}
async function select(page,name,value){const combo=page.getByRole('combobox',{name,exact:true});await combo.click();const id=await combo.getAttribute('aria-controls');await page.locator(`[id="${id}"] [role="option"][data-value="${value}"]`).click();}
async function getCalls(page){return page.evaluate(()=>window.calls);}
for(const width of [1440,390])test(`actual workspace/detail safe summaries and delivery states ${width}`,async({page})=>{
 const errors=[];page.on('pageerror',e=>errors.push(e.message));await start(page,width);
 await expect(page.getByRole('row').filter({hasText:'PR #1'})).toContainText('已有更新的审阅证据');
 const retry=page.getByRole('row').filter({hasText:'PR #2'});await expect(retry).toContainText('等待重试');await expect(retry).toContainText('尝试 3 次');await expect(retry.locator('time')).toHaveCount(2);
 await expect(page.getByRole('row').filter({hasText:'PR #3'})).toContainText('准备需要人工关注');await expect(page.getByRole('row').filter({hasText:'PR #4'})).toContainText('准备已恢复');
 const multi=page.getByRole('row').filter({hasText:'PR #5'});for(const label of ['回执待核实','回执核实需关注','回执核实已耗尽','回执已核实'])await expect(multi).toContainText(label);
 await expect(page.getByRole('row').filter({hasText:'PR #6'})).toContainText('暂无回执核实记录');
 await multi.getByRole('button',{name:'详情',exact:true}).click();const detail=page.getByRole('dialog');await expect(detail).toBeVisible();await expect.poll(async()=>{const box=await page.locator('.arco-drawer').boundingBox();return Boolean(box&&box.x>=-1&&box.x+box.width<=width+1&&Math.abs(box.width-Math.min(720,width))<2&&Math.abs(box.y)<1);}).toBe(true);
 const deliveries=detail.locator('.review-delivery');await expect(deliveries).toHaveCount(5);for(const [i,label]of ['回执待核实','回执核实需关注','回执核实已耗尽','回执已核实','暂无回执核实记录'].entries())await expect(deliveries.nth(i)).toContainText(label);
 await expect(deliveries.nth(0).locator('time')).toHaveCount(1);await expect(deliveries.nth(1).locator('time')).toHaveCount(0);
 await expect(page.getByRole('row').filter({hasText:'PR #3'})).toContainText('资源来源或读取权限未通过安全校验');
 await expect(page.locator('body')).not.toContainText('injected-secret');expect((await getCalls(page)).every(([,method])=>method==='GET')).toBe(true);expect(errors).toEqual([]);expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1)).toBe(true);await page.screenshot({path:test.info().outputPath(`readonly-detail-${width}.png`),fullPage:false,animations:'disabled'});
 await page.keyboard.press('Escape');await expect(detail).not.toBeVisible();await page.getByRole('row').filter({hasText:'PR #3'}).getByRole('button',{name:'详情',exact:true}).click();await expect(page.getByRole('dialog')).toContainText('资源来源或读取权限未通过安全校验');await expect(page.getByRole('dialog')).not.toContainText('injected-secret');
});
test('fixed filters survive empty pages and are retained on pagination',async({page})=>{
 await start(page);await select(page,'取代原因','NEWER_EVIDENCE');await expect(page.getByRole('row').filter({hasText:'PR #1'})).toBeVisible();
 await select(page,'准备状态','RETRY');await expect(page.getByRole('row').filter({has:page.getByRole('button',{name:'详情',exact:true})})).toHaveCount(0);
 for(const [name,count]of [['审阅状态',23],['取代原因',5],['准备状态',4],['回执核实',5]]){const combo=page.getByRole('combobox',{name,exact:true});await combo.click();const id=await combo.getAttribute('aria-controls');await expect(page.locator(`[id="${id}"] [role="option"]`)).toHaveCount(count);await page.keyboard.press('Escape');}
 await select(page,'取代原因','ALL');await select(page,'审阅状态','PENDING');await expect(page.getByRole('row').filter({hasText:'PR #2'})).toBeVisible();
 await page.getByRole('button',{name:'更多历史'}).click();await expect(page.getByRole('row').filter({hasText:'PR #77'})).toBeVisible();
 const urls=(await getCalls(page)).map(([p])=>new URL(p,'https://fixture.test'));const paged=urls.find(u=>u.searchParams.has('before'));expect(paged.searchParams.get('state')).toBe('PENDING');expect(paged.searchParams.get('preparation')).toBe('RETRY');expect(paged.searchParams.get('scope')).toBe('scope');
 expect((await getCalls(page)).every(([,method])=>method==='GET')).toBe(true);
});
test('late filter response cannot overwrite current filter even when abort is ignored',async({page})=>{
 await start(page);await page.evaluate(()=>window.hold='reconciliation=PENDING');await select(page,'回执核实','PENDING');await expect.poll(()=>page.evaluate(()=>Object.keys(window.pending))).toContain('reconciliation=PENDING');
 await select(page,'回执核实','RECONCILED');await expect(page.getByRole('row').filter({hasText:'PR #5'})).toBeVisible();
 await page.evaluate(()=>window.pending['reconciliation=PENDING']());await expect.poll(()=>page.evaluate(()=>Object.keys(window.pending).length)).toBe(0);
 await select(page,'回执核实','ALL');await page.evaluate(()=>window.hold='preparation=RETRY');await select(page,'准备状态','RETRY');await expect.poll(()=>page.evaluate(()=>Object.keys(window.pending))).toContain('preparation=RETRY');await select(page,'准备状态','HELD');await expect(page.getByRole('row').filter({hasText:'PR #3'})).toBeVisible();
 await page.evaluate(()=>window.pending['preparation=RETRY']());await expect(page.getByRole('row').filter({hasText:'PR #2'})).toHaveCount(0);await expect(page.getByRole('row').filter({hasText:'PR #3'})).toBeVisible();
});
test('late pagination cannot append across filter or repository changes',async({page})=>{
 await start(page);await page.evaluate(()=>window.hold='before=100');await page.getByRole('button',{name:'更多历史'}).click();await expect.poll(()=>page.evaluate(()=>Object.keys(window.pending))).toContain('before=100');
 await select(page,'准备状态','RETRY');await expect(page.getByRole('row').filter({hasText:'PR #2'})).toBeVisible();await page.evaluate(()=>window.pending['before=100']());await expect(page.getByRole('row').filter({hasText:'PR #77'})).toHaveCount(0);
 await select(page,'准备状态','ALL');await expect(page.getByRole('row').filter({hasText:'PR #1'})).toBeVisible();await page.evaluate(()=>window.hold='before=100');await page.getByRole('button',{name:'更多历史'}).click();await expect.poll(()=>page.evaluate(()=>Object.keys(window.pending))).toContain('before=100');
 await select(page,'审阅仓库','other|other/repo');await expect(page.getByRole('row').filter({hasText:'PR #99'})).toBeVisible();await page.evaluate(()=>window.pending['before=100']());await expect(page.getByRole('row').filter({hasText:'PR #77'})).toHaveCount(0);await expect(page.getByRole('row').filter({hasText:'PR #99'})).toBeVisible();
});
test('late closed detail cannot reappear after status filters change',async({page})=>{
 await start(page);await page.evaluate(()=>window.hold='/reviews/events/super?');await page.getByRole('row').filter({hasText:'PR #1'}).getByRole('button',{name:'详情',exact:true}).click();await expect.poll(()=>page.evaluate(()=>Object.keys(window.pending))).toContain('/reviews/events/super?');
 await page.locator('.arco-drawer-close-icon').click();await expect(page.getByRole('dialog')).not.toBeVisible();await select(page,'准备状态','HELD');await page.evaluate(()=>window.pending['/reviews/events/super?']());await expect(page.getByRole('dialog')).not.toBeVisible();await expect(page.getByRole('row').filter({hasText:'PR #3'})).toBeVisible();expect((await getCalls(page)).every(([,method])=>method==='GET')).toBe(true);
});

test('continuation todo filters before pagination and shows an actionable code blocker in detail',async({page})=>{
 await start(page);
 await select(page,'续审待办','OPEN');
 const row=page.getByRole('row').filter({has:page.getByText('PR #7',{exact:true})});
 await expect(row).toContainText('审阅未完成 · 等待冷却结束');
 await expect(row).toContainText('代码资源读取失败');
 await expect(row).toContainText('同一提交已续审 1/2 次');
 await expect(page.getByRole('row').filter({hasText:'PR #4'})).toHaveCount(0);
 await page.getByRole('button',{name:'更多历史'}).click();
 await expect(page.getByRole('row').filter({hasText:'PR #77'})).toBeVisible();
 await row.getByRole('button',{name:'详情',exact:true}).click();
 await expect(page.getByRole('dialog')).toContainText('冷却结束后重新核对证据');
 const paged=(await getCalls(page)).map(([p])=>new URL(p,'https://fixture.test')).find(u=>u.searchParams.has('before'));
 expect(paged.searchParams.get('continuation')).toBe('OPEN');
 expect(paged.searchParams.get('scope')).toBe('scope');
 expect((await getCalls(page)).every(([,method])=>method==='GET')).toBe(true);
});
