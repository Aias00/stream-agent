import {choose as chooseArco,options as selectOptions} from '../arco-select.mjs';
import test from 'node:test';
import assert from 'node:assert/strict';
import {createServer} from 'vite';
import react from '@vitejs/plugin-react';
import {chromium,expect} from '@playwright/test';
import {fileURLToPath} from 'node:url';
test('incident board connects lineage and records explicit human verification without cross-application leakage',async()=>{
 const server=await createServer({configFile:false,root:fileURLToPath(new URL('../../',import.meta.url)),plugins:[react(),{name:'fixture',configureServer(s){s.middlewares.use(async(req,res,next)=>{
 if(req.url!='/fixture.html')return next();
 const html=await s.transformIndexHtml('/fixture.html',`<div id="root"></div><script type="module">
 import React from 'react';import {createRoot} from 'react-dom/client';import {IncidentBoard} from '/src/IncidentBoard.tsx';
 window.actions=[];let issue={incident_id:'issue-1',status:'BLOCKED',reason:'NO_EXPLICIT_HANDLER_RULE',source_task:'source-task',task_id:'handler-task',decision_id:'route-decision',created_at:Date.now(),updated_at:Date.now(),attempt_no:0,source:{task_type:'ci.failure',code:'CI_FAILED',evidence_ref:'https://github.com/example/project/actions/runs/1'},manual:{revision:0},history:[],routing:{decision:{outcome:'NO_MATCH'}},handler:{status:'FAILED',error_code:'NEEDS_EVIDENCE'}};
 async function api(path,options={}){if(path==='/integrations/clients')return {items:[{id:'repo-triage-development',name:'PR review'},{id:'other',name:'Other application'}]};if(path.includes('/other/'))return {items:[],limit:100};if(options.method==='POST'){window.actions.push(JSON.parse(options.body));await new Promise(resolve=>setTimeout(resolve,100));const body=JSON.parse(options.body);issue={...issue,manual:{revision:issue.manual.revision+1,assignee:'admin',evidence_ref:body.evidence_ref},history:[...issue.history,{revision:issue.manual.revision+1,actor:'admin',action:body.action,note:body.note,evidence_ref:body.evidence_ref,created_at:Date.now()}],status:body.action==='RESOLVE'?'RESOLVED':issue.status};return issue;}if(path.endsWith('/issue-1'))return JSON.parse(JSON.stringify(issue));return {items:[issue],limit:100};}
 createRoot(document.getElementById('root')).render(React.createElement(IncidentBoard,{api}));</script>`);res.writeHead(200,{'Content-Type':'text/html'});res.end(html);
 });}}],server:{host:'127.0.0.1',port:0},appType:'custom'});let browser;
 try{await server.listen();browser=await chromium.launch();const page=await browser.newPage();await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/fixture.html`);
 await page.getByRole('button',{name:'查看处理链路'}).click();const detail=page.getByRole('region',{name:'问题处理详情'});
 await expect(detail.getByText('来源任务：source-task')).toBeVisible();await expect(detail.getByText(/处理：handler-task/)).toBeVisible();
 await page.getByText('人工兜底处理',{exact:true}).click();await page.getByLabel('处理说明',{exact:true}).fill('Investigating missing channel');await page.getByRole('button',{name:'记录处理',exact:true}).click();await expect(detail.getByText('CLAIM · admin')).toBeVisible();
 await chooseArco(page.getByLabel('人工处理操作'),'RESOLVE');await page.getByLabel('处理说明',{exact:true}).fill('CI rerun passed');await expect(page.getByRole('button',{name:'记录处理',exact:true})).toBeDisabled();await page.getByLabel('验证证据或引用',{exact:true}).fill('https://github.com/example/project/actions/runs/2');await page.getByRole('button',{name:'记录处理',exact:true}).click();await expect(detail.getByText('RESOLVE · admin')).toBeVisible();assert.equal(await page.evaluate(()=>window.actions[1].revision),1);
 await chooseArco(page.getByLabel('问题所属应用'),'other');await expect(page.getByText('当前应用没有问题记录。')).toBeVisible();await expect(page.getByText('CI rerun passed',{exact:true})).toHaveCount(0);
 }finally{await browser?.close();await server.close();}
});
