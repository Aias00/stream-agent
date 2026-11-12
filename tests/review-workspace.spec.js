import {test,expect} from '@playwright/test';
import {fileURLToPath} from 'node:url';
import {spawn} from 'node:child_process';import {writeFileSync,rmSync} from 'node:fs';import net from 'node:net';
let server,origin;const fixture='frontend/.review-workspace-test.html';
const workspace=fileURLToPath(new URL('../examples/repo-triage/ui/ReviewWorkspace.tsx',import.meta.url));
test.beforeAll(async()=>{const s=net.createServer();await new Promise(r=>s.listen(0,'127.0.0.1',r));const port=s.address().port;await new Promise(r=>s.close(r));origin=`http://127.0.0.1:${port}`;
writeFileSync(fixture,`<div id="root"></div><script type="module">import React from 'react';import {createRoot} from 'react-dom/client';import ReviewWorkspace from ${JSON.stringify('/@fs/'+workspace)};import '/src/admin.css';import '/src/workbench.css';import '/src/linear-workspace.css';createRoot(document.getElementById('root')).render(React.createElement('div',{className:'workbench'},React.createElement(ReviewWorkspace)));</script>`);server=spawn(process.execPath,['node_modules/vite/bin/vite.js','--config','frontend/vite.config.ts','--port',String(port),'--strictPort'],{stdio:'ignore'});await expect.poll(async()=>{try{return(await fetch(origin+'/.review-workspace-test.html')).status;}catch{return 0;}}).toBe(200);});
test.afterAll(()=>{server?.kill();rmSync(fixture,{force:true});});
const item={repo:'apache/shenyu',number:12,title:'Fix gateway',state:'WAITING',kind:'PR',github_url:'https://github.com/apache/shenyu/pull/12',interaction:{version:1,target:{id:'1'},state:'READY',actions:[{id:'answer',enabled:true,input:{maxLength:700,reference:'attention',question:'Which behavior?'}}]},event_count:1,latest:{id:1,state:'WAITING',attention_id:'attention',blocking_question:{attention_id:'attention',question:'Which behavior?'},result:{summary:'Needs confirmation'}},history:[]};
test('platform session connects business without a second password and preserves scoped writes',async({page})=>{
 const writes=[];await page.route('**/business-apps/repo-triage/api/**',async r=>{const path=new URL(r.request().url()).pathname;const body=r.request().postDataJSON();if(r.request().method()==='POST'){writes.push({path,body});if(!path.endsWith('/login'))expect(r.request().headers()['x-csrf-token']).toBe('proof');}
 if(path.endsWith('/session'))return r.fulfill({json:{csrf:'proof'}});
 if(path.endsWith('/login'))return r.fulfill({json:{csrf:'proof'}});
 if(path.endsWith('/items'))return r.fulfill({json:{items:[item],automatic_reviews:false}});
 if(path.endsWith('/intake'))return r.fulfill({json:{event_id:1,new_snapshot:false}});
 if(path.endsWith('/answer'))return r.fulfill({json:{state:'ANSWERED'}});
 return r.fulfill({json:item});});
 await page.goto(origin+'/.review-workspace-test.html');await expect(page.getByLabel('审阅业务密码')).toHaveCount(0);
 await page.getByLabel('录入 PR 或 Issue 地址').fill('https://github.com/apache/shenyu/pull/12');await page.getByRole('button',{name:'采集并加入队列'}).click();await expect(page.getByText('Which behavior?')).toBeVisible();await page.getByLabel('审阅事项人工回答').fill('Keep old behavior');await page.getByRole('button',{name:'提交回答并续办'}).click();await expect(page.locator('.wb-notice[role=status]')).toContainText('回答已保存');
 expect(writes.map(w=>w.path.split('/').at(-1))).toEqual(['intake','answer']);expect(writes[1].body.attention_id).toBe('attention');expect(writes[1].body.key).toBeTruthy();
});
test('failed reply retries the identical operation and does not start another task',async({page})=>{
 const keys=[];let attempts=0;await page.route('**/business-apps/repo-triage/api/**',async r=>{const path=new URL(r.request().url()).pathname;
 if(path.endsWith('/session'))return r.fulfill({json:{csrf:'proof'}});if(path.endsWith('/items'))return r.fulfill({json:{items:[item],automatic_reviews:false}});
 if(path.endsWith('/answer')){keys.push(r.request().postDataJSON().key);return ++attempts===1?r.fulfill({status:503,json:{code:'OPERATOR_CHECK_REQUIRED'}}):r.fulfill({json:{state:'ANSWERED'}});}return r.fulfill({json:item});});
 await page.goto(origin+'/.review-workspace-test.html');await page.getByRole('button',{name:/apache\/shenyu #12/}).click();await page.getByLabel('审阅事项人工回答').fill('Confirmed');await page.getByRole('button',{name:'提交回答并续办'}).click();await expect(page.getByRole('alert')).toBeVisible();await page.getByRole('button',{name:'提交回答并续办'}).click();await expect(page.locator('.wb-notice[role=status]')).toContainText('回答已保存');expect(keys[0]).toBe(keys[1]);
});

test('task composer queues supplemental requirements and confirms scoped cancellation',async({page})=>{
 const writes=[];const running={...item,interaction:{version:1,target:{id:'1'},state:'READY',actions:[{id:'supplement',enabled:true,input:{maxLength:500}},{id:'stop',enabled:true}]},state:'RUNNING',latest:{id:1,state:'RUNNING',task_id:'fixture-task'},history:[]};
 await page.route('**/business-apps/repo-triage/api/**',async route=>{const path=new URL(route.request().url()).pathname;if(route.request().method()==='POST'){writes.push({path,body:route.request().postDataJSON()});expect(route.request().headers()['x-csrf-token']).toBe('proof');}
 if(path.endsWith('/session'))return route.fulfill({json:{csrf:'proof'}});if(path.endsWith('/items'))return route.fulfill({json:{items:[running],automatic_reviews:false}});if(path.endsWith('/supplement'))return route.fulfill({json:{state:'ACCEPTED'}});if(path.endsWith('/stop'))return route.fulfill({json:{state:'STOPPED'}});if(path.endsWith('/events'))return route.fulfill({body:'',contentType:'text/event-stream'});return route.fulfill({json:running});});
 await page.goto(origin+'/.review-workspace-test.html');await page.getByRole('button',{name:/apache\/shenyu #12/}).click();
 await page.getByLabel('补充任务要求').fill('Inspect timeout cancellation');await page.getByRole('button',{name:'保存补充并排队'}).click();await expect(page.getByRole('status').first()).toContainText('补充要求已保存');
 expect(writes[0].body.text).toBe('Inspect timeout cancellation');expect(writes[0].body.key).toBeTruthy();
 page.once('dialog',dialog=>dialog.dismiss());await page.getByRole('button',{name:'停止本次执行',exact:true}).click();expect(writes).toHaveLength(1);
 page.once('dialog',dialog=>dialog.accept());await page.getByRole('button',{name:'停止本次执行',exact:true}).click();await expect(page.getByRole('status').first()).toContainText('本次执行已停止');expect(writes).toHaveLength(2);expect(writes[1].path).toContain('/events/1/stop');expect(writes.some(w=>w.path.endsWith('/publish'))).toBe(false);
});

for(const interaction of [undefined,{version:1,target:{id:'other'},state:'READY',actions:[{id:'stop',enabled:true}]},{version:2,target:{id:'1'},state:'READY',actions:[]}])test(`missing or incompatible action contract fails closed ${JSON.stringify(interaction)}`,async({page})=>{
 const writes=[];await page.route('**/business-apps/repo-triage/api/**',r=>{const path=new URL(r.request().url()).pathname;if(r.request().method()!=='GET')writes.push(path);if(path.endsWith('/session'))return r.fulfill({json:{csrf:'proof'}});if(path.endsWith('/items'))return r.fulfill({json:{items:[item],automatic_reviews:false}});return r.fulfill({json:{...item,interaction}});});
 await page.goto(origin+'/.review-workspace-test.html');await page.getByRole('button',{name:/apache\/shenyu #12/}).click();await expect(page.getByText('暂时无法读取任务操作，请刷新；执行状态仍可查看。')).toBeVisible();await expect(page.getByRole('button',{name:'提交回答并续办'})).toHaveCount(0);await expect(page.getByRole('button',{name:'停止本次执行',exact:true})).toHaveCount(0);expect(writes).toHaveLength(0);
});
test('workbench shows read-only business summary with incomplete usage and repository filter',async({page})=>{
 const paths=[];await page.route('**/business-apps/repo-triage/api/**',r=>{const u=new URL(r.request().url());expect(r.request().method()).toBe('GET');if(u.pathname.endsWith('/session'))return r.fulfill({json:{csrf:'proof'}});if(u.pathname.endsWith('/items'))return r.fulfill({json:{items:[item],automatic_reviews:false}});if(u.pathname.endsWith('/analytics')){paths.push(u.search);return r.fulfill({json:{generated_at:1700000000,items_count:1,current_head_published_items:0,latest_item_states:{WAITING:1},usage:{known_total_tokens:123,missing_usage_calls:2,uncached_tasks:1,complete:false},retry_usage:{known_total_tokens:20},repositories:['apache/shenyu'],failures:[],rankings:[]}});}return r.fulfill({json:item});});
 await page.goto(origin+'/.review-workspace-test.html');await page.getByText('任务统计与消耗',{exact:true}).click();const summary=page.getByRole('region',{name:'审阅任务汇总'});await expect(summary).toContainText('用量不完整');await expect(summary).toContainText('全历史消耗');await page.getByLabel('汇总仓库').selectOption('apache/shenyu');await expect.poll(()=>paths.some(p=>p.includes('repository=apache%2Fshenyu'))).toBe(true);
});

test('task list fills workspace, filters status and opens a dismissible detail',async({page})=>{
 await page.route('**/business-apps/repo-triage/api/**',r=>{const p=new URL(r.request().url()).pathname;if(p.endsWith('/session'))return r.fulfill({json:{csrf:'proof'}});if(p.endsWith('/items'))return r.fulfill({json:{items:[item,{...item,number:13,title:'Active review',state:'RUNNING',latest:{id:2,state:'RUNNING'}}],automatic_reviews:false}});if(p.endsWith('/analytics'))return r.fulfill({status:503,json:{}});return r.fulfill({json:item});});await page.goto(origin+'/.review-workspace-test.html');await expect(page.getByRole('region',{name:'审阅事项详情'})).toHaveCount(0);await page.screenshot({path:'/tmp/linear-task-list.png',fullPage:true});await page.getByLabel('任务状态').selectOption('WAITING');await expect(page.locator('.wb-multica-title')).toHaveCount(1);await page.getByRole('button',{name:/apache\/shenyu #12/}).click();await expect(page.getByRole('region',{name:'审阅事项详情'})).toBeVisible();await page.getByRole('button',{name:'关闭事项详情'}).click();await expect(page.getByRole('region',{name:'审阅事项详情'})).toHaveCount(0);await page.setViewportSize({width:390,height:844});expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1)).toBe(true);
});
