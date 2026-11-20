import test from 'node:test';
import assert from 'node:assert/strict';
import {createServer} from 'vite';
import react from '@vitejs/plugin-react';
import {chromium,expect} from '@playwright/test';
import {fileURLToPath} from 'node:url';
test('work console loads lazily, paginates and resets private details when application changes',async()=>{
 const server=await createServer({configFile:false,root:fileURLToPath(new URL('../../',import.meta.url)),plugins:[react(),{name:'fixture',configureServer(s){s.middlewares.use(async(req,res,next)=>{
 if(req.url!='/fixture.html')return next();
 const html=await s.transformIndexHtml('/fixture.html',`<div id="root"></div><script type="module">
 import React from 'react';import {createRoot} from 'react-dom/client';import {WorkItemsAdmin} from '/src/WorkItemsAdmin.tsx';
 window.calls=[];async function api(path,options={}){window.calls.push({path,method:options.method||'GET'});if(path.endsWith('/tasks'))return {items:[]};if(path.includes('/other/'))return {items:[]};if(path.includes('/one'))return {id:'one',goal:'Private goal',status:'OPEN',stage:'WAITING_INPUT',wakeups:[{wakeup_id:'timer',wakeup_key:'ci',about:'Wait for CI',due_at:Date.now()+60000,status:'SCHEDULED',last_error:null}],revision:3,deadline:Date.now(),inputs:[],executions:[],reports:[],history:[],attention:[{attention_id:'a',question:'Confirm version?',state:'OPEN'}]};if(path.includes('cursor='))return {items:[{work_id:'two',goal:'Second goal',status:'ENDED',revision:2}]};return {items:[{work_id:'one',goal:'Private goal',status:'OPEN',revision:3}],nextCursor:'one'};}
 function App(){const [client,setClient]=React.useState('food');return React.createElement(React.Fragment,null,React.createElement('button',{onClick:()=>setClient('other')},'Switch application'),React.createElement(WorkItemsAdmin,{api,clientId:client}));}createRoot(document.getElementById('root')).render(React.createElement(App));</script>`);res.writeHead(200,{'Content-Type':'text/html'});res.end(html);
 });}}],server:{host:'127.0.0.1',port:0},appType:'custom'});let browser;
 try{await server.listen();browser=await chromium.launch();const page=await browser.newPage();await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/fixture.html`);assert.equal(await page.evaluate(()=>window.calls.length),0);
 await page.getByRole('button',{name:'查看持续工作',exact:true}).click();await page.getByRole('button',{name:/Private goal/}).click();await expect(page.getByText('Confirm version?',{exact:true})).toBeVisible();await expect(page.getByRole('heading',{name:'预约与事件等待',exact:true})).toBeVisible();await expect(page.getByText(/Wait for CI.*SCHEDULED/)).toBeVisible();await page.getByRole('button',{name:'加载更多事项'}).click();await expect(page.getByRole('button',{name:/Second goal/})).toBeVisible();
 await page.getByRole('button',{name:'Switch application'}).click();await expect(page.getByText('当前应用暂无工作项。')).toBeVisible();await expect(page.getByText('Confirm version?',{exact:true})).toHaveCount(0);assert.equal(await page.evaluate(()=>window.calls.some(c=>c.method!=='GET')),false);
 }finally{await browser?.close();await server.close();}
});
