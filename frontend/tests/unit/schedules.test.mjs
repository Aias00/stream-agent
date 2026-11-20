import test from 'node:test';
import assert from 'node:assert/strict';
import {createServer} from 'vite';
import react from '@vitejs/plugin-react';
import {chromium,expect} from '@playwright/test';
import {fileURLToPath} from 'node:url';
test('central schedule interval and pause update only the selected application',async()=>{
 const server=await createServer({configFile:false,root:fileURLToPath(new URL('../../',import.meta.url)),plugins:[react(),{name:'fixture',configureServer(s){s.middlewares.use(async(req,res,next)=>{
 if(req.url!='/fixture.html')return next();
 const html=await s.transformIndexHtml('/fixture.html',`<div id="root"></div><script type="module">
 import React from 'react';import {createRoot} from 'react-dom/client';import {SchedulesBoard} from '/src/SchedulesBoard.tsx';import {AppProviders} from '/src/AppProviders.tsx';
 window.changes=[];window.reconciliations=[];let runs=[{run_id:"old-unknown",status:"UNKNOWN",code:"EXECUTOR_OFFLINE",created_at:1,finished_at:2,completed_late_at:0},{run_id:"old-late",status:"COMPLETED",code:"OK",created_at:1,finished_at:2,completed_late_at:2}];let row={schedule_id:'daily',revision:1,job_key:'review:apache/shenyu',business_tenant:'team',business_subject:'worker',enabled:true,interval_seconds:3600,next_run_at:Date.now(),active_run:null,failures:0,on_unknown:'BLOCK'};
 async function api(path,options={}){
  if(path==='/integrations/clients')return {items:[{id:'alpha',name:'PR review'},{id:'other',name:'Other application'}]};
  if(path.includes('/other/'))return {items:[]};
  if(options.method==='POST'){const b=JSON.parse(options.body);window.reconciliations.push(b);runs=runs.map(r=>r.run_id===b.run_id?{...r,status:'RECONCILED',code:'OPERATOR_RECONCILED'}:r);return {...row,runs};}
  if(options.method==='PUT'){const b=JSON.parse(options.body);window.changes.push({path,...b});row={...row,revision:row.revision+1,enabled:b.enabled,interval_seconds:b.intervalSeconds,on_unknown:b.onUnknown};return row;}
  return path.endsWith('/daily')?{...row,runs}:{items:[row]};
 }
 createRoot(document.getElementById('root')).render(React.createElement(AppProviders,null,React.createElement(SchedulesBoard,{api})));
 </script>`);res.writeHead(200,{'Content-Type':'text/html'});res.end(html);
 });}}],server:{host:'127.0.0.1',port:0},appType:'custom'});let browser;
 try{
 await server.listen();browser=await chromium.launch();const page=await browser.newPage();await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/fixture.html`);
 await page.getByLabel('执行间隔（秒）').fill('86400');await page.getByRole('combobox',{name:'未知结果策略',exact:true}).click();await page.getByRole('listbox').getByText('ADVANCE：继续下个周期',{exact:true}).click();await expect(page.getByRole('note')).toContainText('仅适用于幂等任务');await page.getByRole('button',{name:'保存周期',exact:true}).click();
 await expect.poll(()=>page.evaluate(()=>window.changes.length)).toBe(1);await expect(page.getByRole('button',{name:'暂停',exact:true})).toBeEnabled();
 await page.getByRole('button',{name:'暂停',exact:true}).click();await expect(page.getByRole('button',{name:'启用',exact:true})).toBeVisible();
 const updates=await page.evaluate(()=>window.changes);assert.equal(updates[0].intervalSeconds,86400);assert.equal(updates[0].onUnknown,'ADVANCE');assert.equal(updates[1].onUnknown,'ADVANCE');assert.equal(updates[1].enabled,false);assert.equal(updates[1].revision,2);
 await page.getByRole('button',{name:'执行记录',exact:true}).click();await expect(page.getByText('延迟回执已接受',{exact:false})).toBeVisible();await page.getByText('核对未知结果并恢复周期',{exact:true}).click();await page.getByLabel('调度对账说明').fill('已核对外部效果');await page.getByRole('button',{name:'已完成对账，恢复周期 · old-unknown',exact:true}).click();await expect.poll(()=>page.evaluate(()=>window.reconciliations)).toEqual([{run_id:'old-unknown',note:'已核对外部效果'}]);await expect(page.getByText('核对未知结果并恢复周期',{exact:true})).toHaveCount(0);
 await page.getByRole('combobox',{name:'调度所属应用',exact:true}).click();await page.getByRole('listbox').getByText('Other application',{exact:true}).click();await expect(page.getByText('该应用尚未登记周期任务。')).toBeVisible();await expect(page.getByRole('heading',{name:'review:apache/shenyu',exact:true})).toHaveCount(0);
 }finally{await browser?.close();await server.close();}
});
