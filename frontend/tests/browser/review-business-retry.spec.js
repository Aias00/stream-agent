import {test,expect} from '@playwright/test';
import {spawn} from 'node:child_process';
import {writeFileSync,rmSync} from 'node:fs';
import net from 'node:net';
let server,origin;const fixture='.review-business-retry.html';
test.beforeAll(async()=>{
 const socket=net.createServer();await new Promise(r=>socket.listen(0,'127.0.0.1',r));const port=socket.address().port;await new Promise(r=>socket.close(r));origin=`http://127.0.0.1:${port}`;
 writeFileSync(fixture,`<div id="root"></div><script type="module">import React from 'react';import{createRoot}from'react-dom/client';import{AppProviders}from'/src/AppProviders.tsx';import Workspace from '/src/JavaReviewWorkspace.tsx';import{createAdminApi}from'/src/admin-api.ts';createRoot(document.getElementById('root')).render(React.createElement(AppProviders,null,React.createElement(Workspace,{api:createAdminApi('fixture-csrf',undefined,'/api/business')})));</script>`);
 server=spawn(process.execPath,['node_modules/vite/bin/vite.js','--config','vite.config.ts','--port',String(port),'--strictPort'],{stdio:'ignore'});
 await expect.poll(async()=>{try{return(await fetch(origin+'/'+fixture)).status}catch{return 0}}).toBe(200);
});
test.afterAll(()=>{server?.kill();rmSync(fixture,{force:true});});
async function setup(page,{state='RECOVERY_BLOCKED',failFirst=false,failRefresh=false}={}){
 let event={event_id:'fixture-event',kind:'PR',item_number:8545,state,task_id:'old-failed-task',diagnostic:'EXECUTION_ENGINE_PROTOCOL',work_id:'fixture-work',execution:{run_status:'FAILED'},snapshot_json:'{}',result_json:'{}',deliveries:[],runtime_policy:[],audit:[],work:[],historical_rows:[]};
 const writes=[],reads=[];
 await page.route('**/api/business/reviews**',async route=>{
  const request=route.request(),url=new URL(request.url());
  if(request.method()!=='GET'){
   writes.push({path:url.pathname,key:request.headers()['idempotency-key'],csrf:request.headers()['x-csrf-token'],body:request.postDataJSON()});
   expect(url.pathname).toBe('/api/business/reviews/events/fixture-event/retry');
   expect(request.headers()['x-csrf-token']).toBe('fixture-csrf');
   if(failFirst&&writes.length===1)return route.fulfill({status:503,json:{code:'REVIEW_EXISTING_CREDENTIAL_UNAVAILABLE'}});
   event={...event,state:'RUNNING',diagnostic:'TASK_ACCEPTED',task_id:'unique-successor',execution:{run_status:'QUEUED'}};
   const {execution:ignored,...responseEvent}=event;return route.fulfill({json:{retry:{input_id:'unique-input'},event:responseEvent}});
  }
  reads.push(url.pathname);
  if(url.pathname.endsWith('/execution'))return route.fulfill({json:{enabled:true,ready:true}});
  if(url.pathname==='/api/business/reviews')return route.fulfill({json:{repositories:[{scope_key:'scope',repository:'apache/shenyu',client_id:'fixture-client',business_tenant:'tenant',business_subject:'subject',owner:'JAVA',epoch:1}]}});
  if(url.pathname.endsWith('/events'))return route.fulfill({json:{items:[event],next_before:0}});
  if(failRefresh&&writes.length)return route.fulfill({status:503,json:{code:'REVIEW_EXISTING_CREDENTIAL_UNAVAILABLE'}});
  return route.fulfill({json:event});
 });
 await page.goto(origin+'/'+fixture);await page.getByRole('button',{name:'详情',exact:true}).click();
 return {writes,reads};
}
test('ordinary workspace explicitly retries with CSRF, reason and one stable request; reads stay read only',async({page})=>{
 const {writes}=await setup(page);const detail=page.getByRole('dialog',{name:'审阅任务详情'});
 await expect(detail.getByLabel('操作原因')).toBeVisible();await expect(detail.getByRole('button',{name:'推进执行',exact:true})).toHaveCount(0);
 await expect(detail.getByRole('button',{name:'重试执行',exact:true})).toBeDisabled();expect(writes).toHaveLength(0);
 await detail.getByLabel('操作原因').fill('已修复协议问题，按用户指令重试一次');
 await detail.getByRole('button',{name:'重试执行',exact:true}).click();await expect(detail).toContainText('unique-successor');
 expect(writes).toHaveLength(1);expect(writes[0].key).toBeTruthy();expect(writes[0].body.reason).toBe('已修复协议问题，按用户指令重试一次');
 await detail.getByRole('button',{name:'刷新详情'}).click();await expect(detail).toContainText('unique-successor');expect(writes).toHaveLength(1);
 await page.reload();await page.getByRole('button',{name:'详情',exact:true}).click();expect(writes).toHaveLength(1);
});
test('error is visible and re-submitting same reason reuses idempotency across refresh',async({page})=>{
 const {writes}=await setup(page,{failFirst:true});const detail=page.getByRole('dialog',{name:'审阅任务详情'});
 await detail.getByLabel('操作原因').fill('User approved one retry');await detail.getByRole('button',{name:'重试执行',exact:true}).click();await expect(detail.getByRole('alert')).toContainText('现有业务执行凭据暂时不可用');
 await detail.getByRole('button',{name:'刷新详情'}).click();await detail.getByLabel('操作原因').fill('User approved one retry');await detail.getByRole('button',{name:'重试执行',exact:true}).click();await expect(detail).toContainText('unique-successor');
 expect(writes).toHaveLength(2);expect(writes[0].key).toBe(writes[1].key);expect(writes.every(w=>w.path.endsWith('/retry'))).toBe(true);
});
test('preparation hold explains recovery and never offers an ineffective advance or technical retry',async({page})=>{
 const {writes}=await setup(page,{state:'PREPARATION_HELD'});const detail=page.getByRole('dialog',{name:'审阅任务详情'});
 await expect(detail).toContainText('需要通过原恢复准备流程处理');await expect(detail.getByRole('button',{name:'推进执行',exact:true})).toHaveCount(0);await expect(detail.getByRole('button',{name:'重试执行',exact:true})).toHaveCount(0);
 await expect(detail.getByRole('button',{name:'暂停后续消费'})).toBeVisible();expect(writes).toHaveLength(0);
});

test('successful retry state remains visible if the following detail read fails',async({page})=>{
 const {writes}=await setup(page,{failRefresh:true});const detail=page.getByRole('dialog',{name:'审阅任务详情'});
 await detail.getByLabel('操作原因').fill('retry once');await detail.getByRole('button',{name:'重试执行',exact:true}).click();
 await expect(detail).toContainText('unique-successor');await expect(detail.locator('.review-state')).toHaveText('审阅处理中');await expect(detail.locator('.review-execution-summary')).toContainText('尚无执行记录');await expect(detail.getByRole('alert')).toContainText('现有业务执行凭据暂时不可用');expect(writes).toHaveLength(1);
});
