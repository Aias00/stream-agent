import test from 'node:test';
import assert from 'node:assert/strict';
import {createServer} from 'vite';
import react from '@vitejs/plugin-react';
import {chromium,expect} from '@playwright/test';
import {fileURLToPath} from 'node:url';
import {resolve} from 'node:path';

test('typed schedule editor preserves PR aliases, validates capability inputs, and keeps scoped frozen input on toggle',async()=>{
 const root=fileURLToPath(new URL('../../',import.meta.url));
 const server=await createServer({configFile:false,root,cacheDir:resolve(root,'target/generic-dispatch-vite'),plugins:[react(),{name:'offline-schedule-fixture',configureServer(s){s.middlewares.use(async(req,res,next)=>{
 if(req.url!='/fixture.html')return next();
 const html=await s.transformIndexHtml('/fixture.html',`<div id="root"></div><script type="module">
 import React from 'react';import {createRoot} from 'react-dom/client';import {SchedulesBoard} from '/src/SchedulesBoard.tsx';import {AppProviders} from '/src/AppProviders.tsx';import {AdminApiError} from '/src/admin-api.ts';
 window.changes=[];let rows=[];
 const jobs=[{job_key:'capability:fixture',job_type:'capability.call',schema_version:1,label:'Synthetic capability',capability_id:'fixture.text',capability_version:'2',business_tenant:'team',business_subject:'worker',input_schema:{type:'object',required:['text'],properties:{text:{type:'string'}}}},{job_key:'reviews:fixture/review',job_type:'review.native',schema_version:1,label:'fixture/review',repository:'fixture/review',business_tenant:'',business_subject:'',input_schema:{type:'object',additionalProperties:false}}];
 async function api(path,options={}){
  if(path==='/integrations/clients')return {items:[{id:'alpha',name:'Fixture application'},{id:'other',name:'Other application'}]};
  if(path.includes('/other/'))return {items:[]};
  if(path.endsWith('/supported-jobs'))return {items:jobs};
  if(path.endsWith('/preview'))return {timezone:'UTC',next_runs:[1,2,3,4,5]};
  if(options.method==='PUT'){
   const b=JSON.parse(options.body);window.changes.push({path,...b});
   if(b.jobType==='capability.call'&&b.input.text!=='offline fixture')throw new AdminApiError(422,'SCHEDULE_INPUT_INVALID');
   const id=decodeURIComponent(path.split('/').at(-1));const old=rows.find(r=>r.schedule_id===id);const row={schedule_id:id,revision:(old?.revision||0)+1,job_key:b.jobKey,job_type:b.jobType,job_schema_version:b.schemaVersion,job_input_json:JSON.stringify(b.input),business_tenant:b.businessTenant,business_subject:b.businessSubject,enabled:b.enabled,interval_seconds:b.intervalSeconds,schedule_type:b.scheduleType,cron_expression:b.cronExpression,timezone:b.timezone,on_unknown:b.onUnknown,next_run_at:1,active_run:null,failures:0};rows=rows.filter(r=>r.schedule_id!==id).concat(row);return row;
  }
  return {items:rows};
 }
 createRoot(document.getElementById('root')).render(React.createElement(AppProviders,null,React.createElement(SchedulesBoard,{api})));
 </script>`);res.writeHead(200,{'Content-Type':'text/html'});res.end(html);
 });}}],server:{host:'127.0.0.1',port:0},appType:'custom'});
 let browser;
 try{
  await server.listen();browser=await chromium.launch();const page=await browser.newPage();
  const external=[];page.on('request',r=>{if(!r.url().startsWith('http://127.0.0.1:'))external.push(r.url());});
  await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/fixture.html`);
  await page.getByRole('button',{name:'新建周期任务',exact:true}).click();
  await page.getByLabel('任务标识',{exact:true}).fill('generic');
  const save=page.getByRole('button',{name:'保存任务',exact:true});await expect(save).toBeDisabled();
  await page.getByRole('combobox',{name:'业务任务',exact:true}).click();await page.getByRole('listbox').getByText('Synthetic capability · team / worker',{exact:true}).click();
  await page.getByLabel('能力输入（JSON）',{exact:true}).fill('[]');await expect(save).toBeDisabled();await expect(page.getByText('请输入不超过 4000 字节的 JSON 对象。')).toBeVisible();
  await page.getByLabel('能力输入（JSON）',{exact:true}).fill('{"text":"invalid"}');await save.click();
  await expect(page.getByText('任务输入不符合所选能力的输入定义，请检查 JSON 字段与取值。')).toBeVisible();
  await expect(page.getByLabel('能力输入（JSON）',{exact:true})).toHaveValue('{"text":"invalid"}');
  await page.getByLabel('能力输入（JSON）',{exact:true}).fill('{"text":"offline fixture"}');await page.getByRole('button',{name:'预览未来 5 次'}).click();await expect(page.getByLabel('服务器预览')).toBeVisible();await save.click();
  await expect(page.getByRole('heading',{name:'capability:fixture',exact:true})).toBeVisible();await page.getByRole('button',{name:'启用',exact:true}).click();
  await expect(page.getByRole('button',{name:'暂停',exact:true})).toBeVisible();
  let changes=await page.evaluate(()=>window.changes);assert.equal(changes[1].enabled,false);assert.equal(changes[1].jobType,'capability.call');assert.equal(changes[1].schemaVersion,1);assert.equal(changes[1].businessTenant,'team');assert.deepEqual(changes[2].input,{text:'offline fixture'});assert.equal(changes[2].revision,1);assert.equal(changes[2].enabled,true);
  await page.getByRole('button',{name:'新建周期任务',exact:true}).click();await page.getByLabel('任务标识',{exact:true}).fill('review');await page.getByRole('combobox',{name:'业务任务',exact:true}).click();await page.getByRole('listbox').getByText('fixture/review · 默认租户 / 默认主体',{exact:true}).click();
  await expect(page.getByLabel('能力输入（JSON）',{exact:true})).toHaveCount(0);await page.getByRole('button',{name:'保存任务',exact:true}).click();await expect(page.getByRole('heading',{name:'reviews:fixture/review',exact:true})).toBeVisible();
  changes=await page.evaluate(()=>window.changes);assert.equal(changes[3].jobKey,'reviews:fixture/review');assert.equal(changes[3].jobType,'review.native');assert.equal(changes[3].enabled,false);assert.deepEqual(changes[3].input,{});
  await page.getByRole('combobox',{name:'调度所属应用',exact:true}).click();await page.getByRole('listbox').getByText('Other application',{exact:true}).click();await expect(page.getByText('该应用尚未登记周期任务。')).toBeVisible();assert.deepEqual(external,[]);
 }finally{await browser?.close();await server.close();}
});
