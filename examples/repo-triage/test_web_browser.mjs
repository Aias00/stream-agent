import test from 'node:test';
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {createInterface} from 'node:readline';
import {fileURLToPath} from 'node:url';
import {chromium,expect} from '@playwright/test';

async function fixture(run,{waiting=false,automatic=false}={}){
 const child=spawn('python3',[fileURLToPath(new URL('./test_web.py',import.meta.url)),'--serve-fixture',...(waiting?['--waiting-fixture']:[]),...(automatic?['--automatic-fixture']:[])],{stdio:['ignore','pipe','ignore']});
 let browser;
 try{
  const lines=createInterface({input:child.stdout});
  const config=await new Promise((resolve,reject)=>{const timer=setTimeout(()=>reject(Error('Fixture startup timeout')),10000);lines.once('line',line=>{clearTimeout(timer);resolve(JSON.parse(line));});child.once('exit',()=>{clearTimeout(timer);reject(Error('Fixture exited'));});});
  browser=await chromium.launch({headless:true});const page=await browser.newPage();const errors=[];page.on('pageerror',error=>errors.push(error.name));
  await page.goto(config.origin+'/reviews/');await expect(page.locator('#login')).toBeVisible();
  await run(page,config);assert.deepEqual(errors,[]);
 }finally{await browser?.close();child.kill('SIGTERM');}
}

test('independent login, repository selection, safe text, usage refresh and logout',()=>fixture(async(page,config)=>{
 await page.locator('#access-key').fill('wrong');await page.getByRole('button',{name:'进入审阅工作台 →'}).click();await expect(page.locator('#login-error')).toContainText('业务访问密钥不正确');
 await page.locator('#access-key').fill(config.key);await page.getByRole('button',{name:'进入审阅工作台 →'}).click();await expect(page.locator('#workspace')).toBeVisible();
 await expect(page.locator('.item')).toHaveCount(2);
 await page.getByRole('button').filter({hasText:'Review <img'}).click();
 await expect(page.locator('#detail')).toContainText('Validated fixture recommendation');
 await expect(page.locator('#detail')).toContainText('Patch changed');
 await expect(page.locator('#detail')).toContainText('尚未刷新用量');
 assert.equal(await page.locator('img').count(),0);assert.equal(await page.evaluate(()=>window.__injected),undefined);
 await page.getByRole('button',{name:'刷新本次用量'}).click();await expect(page.locator('#detail .usage-cell strong').first()).toHaveText('10');
 await expect(page.locator('#detail')).toContainText('完整用量 · 1 次模型调用');
 await expect(page.locator('#stream-status')).toContainText('执行已结束');
 await page.locator('#state').selectOption('ISSUE');await expect(page.locator('.item')).toHaveCount(1);
 await page.locator('#logout').click();await expect(page.locator('#login')).toBeVisible();await expect(page.locator('#items')).toBeEmpty();
}));

test('mobile console stays within viewport',()=>fixture(async(page,config)=>{
 await page.setViewportSize({width:390,height:844});await page.locator('#access-key').fill(config.key);await page.getByRole('button',{name:'进入审阅工作台 →'}).click();await expect(page.locator('.item')).toHaveCount(2);
 assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth<=window.innerWidth),true);
}));


test('unanswered question can be answered without creating a model task in the page',()=>fixture(async(page,config)=>{
 await page.locator('#access-key').fill(config.key);await page.getByRole('button',{name:'进入审阅工作台 →'}).click();
 await page.getByRole('button').filter({hasText:'Need reproduction'}).click();
 await expect(page.locator('#detail')).toContainText('Which version?');
 await page.getByRole('textbox',{name:'人工补充回答'}).fill('Confirmed version 2.1');
 await page.getByRole('button',{name:'提交回答并续办'}).click();
 await expect(page.getByRole('textbox',{name:'人工补充回答'})).toHaveCount(0);
 await expect(page.locator('#detail')).toContainText('待调度');
},{waiting:true}));


test('automatic mode displays publication policy without a manual confirmation button',()=>fixture(async(page,config)=>{
 await page.locator('#access-key').fill(config.key);await page.getByRole('button',{name:'进入审阅工作台 →'}).click();
 await page.getByRole('button').filter({hasText:'Review <img'}).click();
 await expect(page.locator('#detail')).toContainText('已启用自动提交');
 await expect(page.getByRole('button',{name:'发布 Review'})).toBeHidden();
},{automatic:true}));


test('partitioned review displays child progress, verdicts and aggregate usage',()=>fixture(async(page,config)=>{
 await page.route('**/reviews/api/items/*',async route=>{
  const response=await route.fetch();const item=await response.json();
  for(const event of [...item.history,item.latest]){event.review_execution={total:7,completed:3,tasks:[{node:'part-0',level:0,task_id:event.task_id,state:'DONE',verdict:'PASS'}]};event.review_usage={tasks:8,complete:true,model_calls:8,missing_usage_calls:0,known_total_tokens:12500,total_tokens:12500,known_input_tokens:10000,input_tokens:10000,known_output_tokens:2500,output_tokens:2500};}
  await route.fulfill({response,json:item});
 });
 await page.locator('#access-key').fill(config.key);await page.getByRole('button',{name:'进入审阅工作台 →'}).click();
 await page.getByRole('button').filter({hasText:'Review <img'}).click();
 await expect(page.locator('#detail')).toContainText('3/7 个分批或汇总任务已完成');
 await expect(page.locator('#detail')).toContainText('part-0 · 分析完成 · 审阅通过');
 await expect(page.getByRole('button',{name:'查看执行过程'})).toBeVisible();
 await expect(page.locator('#detail .usage-cell strong').nth(2)).toHaveText('12,500');
}));


test('expired evidence is visible and cannot be manually republished',()=>fixture(async(page,config)=>{
 await page.route('**/reviews/api/items/*',async route=>{
  const response=await route.fetch();const item=await response.json();
  for(const event of [...item.history,item.latest])event.evidence_expired_at=1;
  await route.fulfill({response,json:item});
 });
 await page.locator('#access-key').fill(config.key);await page.getByRole('button',{name:'进入审阅工作台 →'}).click();
 await page.getByRole('button').filter({hasText:'Review <img'}).click();
 await expect(page.locator('#detail')).toContainText('原始审阅证据已按合并状态或保留期限清理');
 await expect(page.getByRole('button',{name:'发布 Review'})).toBeDisabled();
}));


test('verified merged PR is labelled and cannot be manually reviewed again',()=>fixture(async(page,config)=>{
 await page.route('**/reviews/api/items/*',async route=>{
  const response=await route.fetch();const item=await response.json();
  for(const event of [...item.history,item.latest]){event.merged=true;event.blocking_question={attention_id:'old-question',question:'Need more context'};}
  await route.fulfill({response,json:item});
 });
 await page.locator('#access-key').fill(config.key);await page.getByRole('button',{name:'进入审阅工作台 →'}).click();
 await page.getByRole('button').filter({hasText:'Review <img'}).click();
 await expect(page.locator('#detail')).toContainText('已合并');
 await expect(page.getByRole('textbox',{name:'人工补充回答'})).toHaveCount(0);
 await expect(page.getByRole('button',{name:'发布 Review'})).toBeDisabled();
}));

test('completed uncertain review has a separate verdict filter and pending human input is not running',()=>fixture(async(page,config)=>{
 await page.route('**/reviews/api/items',async route=>{
  const response=await route.fetch(),value=await response.json();
  for(const item of value.items){
   if(item.kind==='PR')item.latest.result.review_verdict='INCONCLUSIVE';
   else {item.state='WAITING';item.latest.state='PENDING';item.latest.display_state='WAITING';}
  }
  await route.fulfill({response,json:value});
 });
 await page.locator('#access-key').fill(config.key);await page.getByRole('button',{name:'进入审阅工作台 →'}).click();
 await expect(page.locator('#stats')).toContainText('另有 1 项等待人工补充');
 await expect(page.locator('#stats')).toContainText('1 项结论不确定');
 await page.locator('#state').selectOption('INCONCLUSIVE');await expect(page.locator('.item')).toHaveCount(1);
 await expect(page.locator('.item')).toContainText('分析完成');await expect(page.locator('.item')).toContainText('结论不确定');
 await page.locator('#state').selectOption('RUNNING');await expect(page.locator('.item')).toHaveCount(0);
 await page.locator('#state').selectOption('WAITING');await expect(page.locator('.item')).toHaveCount(1);
}));

test('long reviews fold for display and expand without truncation or HTML execution',()=>fixture(async(page,config)=>{
 const long={summary:'摘要'.repeat(700)+'SUMMARY_END',review_reason:'理由'.repeat(700)+'REASON_END',reply_draft:'正文'.repeat(3500)+'<img src=x onerror="window.__injected=true">BODY_END'};
 await page.route('**/reviews/api/items/*',async route=>{
  const response=await route.fetch();const data=await response.json();
  for(const event of [data.latest,...(data.history||[])])if(event?.result)Object.assign(event.result,long);
  await route.fulfill({response,json:data});
 });
 await page.locator('#access-key').fill(config.key);await page.getByRole('button',{name:'进入审阅工作台 →'}).click();
 await page.getByRole('button').filter({hasText:'Review <img'}).click();
 await expect(page.locator('#detail .long-review')).toHaveCount(3);
 for(const [index,name]of ['summary','review_reason','reply_draft'].entries()){
  const detail=page.locator('#detail .long-review').nth(index);
  await expect(detail).not.toHaveAttribute('open','');await detail.locator('summary').click();
  await expect(detail.locator('p')).toBeVisible();await expect(detail.locator('p')).toHaveText(long[name]);
 }
 assert.equal(await page.locator('img').count(),0);assert.equal(await page.evaluate(()=>window.__injected),undefined);
}));
