import test from 'node:test';
import assert from 'node:assert/strict';
import {createServer} from 'vite';
import react from '@vitejs/plugin-react';
import {chromium,expect} from '@playwright/test';
import {fileURLToPath} from 'node:url';
test('SSE progress renders plan counts, nested agent tools and clears old task streams',async()=>{
 const server=await createServer({configFile:false,root:fileURLToPath(new URL('../../',import.meta.url)),plugins:[react(),{name:'fixture',configureServer(s){s.middlewares.use(async(req,res,next)=>{
 if(req.url!='/fixture.html')return next();
 const html=await s.transformIndexHtml('/fixture.html',`<div id="root"></div><script type="module">
 import React from 'react';import {createRoot} from 'react-dom/client';import {TrialLiveProgress} from '/src/ExecutionProgress.tsx';
 window.streams=[];window.EventSource=class {static CLOSED=2;readyState=1;listeners={};constructor(url){this.url=url;window.streams.push(this);}addEventListener(type,fn){this.listeners[type]=fn;}close(){this.readyState=2;}emit(type,data){this.listeners[type]?.({type,data:JSON.stringify(data)});}};
 function App(){const [id,setId]=React.useState('parent');return React.createElement(React.Fragment,null,React.createElement('button',{onClick:()=>setId('other')},'Switch task'),React.createElement(TrialLiveProgress,{base:'/integrations/clients/app/execution-trials',taskId:id,keyId:'credential-id'}));}createRoot(document.getElementById('root')).render(React.createElement(App));</script>`);res.writeHead(200,{'Content-Type':'text/html'});res.end(html);
 });}}],server:{host:'127.0.0.1',port:0},appType:'custom'});let browser;
 try{await server.listen();browser=await chromium.launch();const page=await browser.newPage();await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/fixture.html`);await expect.poll(()=>page.evaluate(()=>window.streams.length)).toBe(1);
 await page.evaluate(()=>window.streams[0].emit('node.dispatched',{data:{id:'helper',task_id:'child',processing:{type:'PROCESSING',component_type:'SubAgentCall',component_id:'parent:helper',parent_id:'parent',name:'代码评审员',status:'EXECUTING',state:'DISPATCHED'},plan:{type:'PROCESSING',component_type:'Plan',component_id:'parent',parent_id:null,name:'执行计划',status:'EXECUTING',state:'RUNNING',completed:2,total:5,tasks:[{id:'helper',name:'评审改动',state:'DISPATCHED'},{id:'done',name:'收集材料',state:'COMPLETED'}]}}}));
 await expect(page.getByText('执行计划（2/5 已完成）')).toBeVisible();await expect(page.getByText('子 Agent：代码评审员 · 执行中 · 执行中')).toBeVisible();await expect.poll(()=>page.evaluate(()=>window.streams.length)).toBe(2);
 await page.evaluate(()=>window.streams[1].emit('tool.started',{data:{processing:{type:'PROCESSING',component_type:'ToolCall',component_id:'tool-1',parent_id:'child',name:'repository_read',status:'EXECUTING',state:'STARTED'}}}));await expect(page.getByText('工具：repository_read · 执行中 · STARTED')).toBeVisible();
 await page.evaluate(()=>window.streams[1].emit('tool.completed',{data:{processing:{type:'PROCESSING',component_type:'ToolCall',component_id:'tool-1',parent_id:'child',name:'repository_read',status:'FINISHED',state:'COMPLETED'}}}));await expect(page.getByText('工具：repository_read · 已结束 · 已完成')).toBeVisible();assert.equal(await page.getByText('工具：repository_read').count(),1);
 await page.getByRole('button',{name:'Switch task'}).click();await expect(page.getByText('执行计划（2/5 已完成）')).toHaveCount(0);assert.equal(await page.evaluate(()=>window.streams.slice(0,2).every(s=>s.readyState===2)),true);assert.ok((await page.evaluate(()=>window.streams.map(s=>s.url))).every(url=>!url.includes('api_key')));
 }finally{await browser?.close();await server.close();}
});
