import test from 'node:test';
import assert from 'node:assert/strict';
import {createServer} from 'vite';
import react from '@vitejs/plugin-react';
import {chromium,expect} from '@playwright/test';
import {fileURLToPath} from 'node:url';
test('knowledge console carries current revision, explicit partition and immutable profile ownership',async()=>{
 const root=fileURLToPath(new URL('../../',import.meta.url));
 const server=await createServer({configFile:false,root,plugins:[react(),{name:'fixture',configureServer(s){s.middlewares.use(async(req,res,next)=>{
 if(req.url!='/fixture.html')return next();
 const html=await s.transformIndexHtml('/fixture.html',`<div id="root"></div><script type="module">
 import React from 'react';import {createRoot} from 'react-dom/client';import {ApplicationKnowledgeAdmin} from '/src/ApplicationKnowledgeAdmin.tsx';
 window.calls=[];let library={id:'private',revision:4,name:'Private',enabled:true,scope:'SUBJECT',allowedAgents:['agent']};
 async function api(path,options={}){const body=options.body?JSON.parse(options.body):null;window.calls.push({path,method:options.method||'GET',body});if(options.method==='POST'&&path.endsWith('/documents')){library={...library,revision:5};return {};}if(options.method==='POST')return body;if(path.includes('/documents?'))return {items:[]};if(path.endsWith('/knowledge-bases'))return {items:[library]};if(path.endsWith('/retrieval-profiles'))return {items:[]};throw new Error(path);}
 createRoot(document.getElementById('root')).render(React.createElement(ApplicationKnowledgeAdmin,{api,clientId:'food'}));</script>`);
 res.writeHead(200,{'Content-Type':'text/html'});res.end(html);
 });}}],server:{host:'127.0.0.1',port:0},appType:'custom'});let browser;
 try{await server.listen();browser=await chromium.launch();const page=await browser.newPage();await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/fixture.html`);
 await page.getByRole('button',{name:'Private · SUBJECT · v4 · 启用',exact:true}).click();await page.getByLabel('业务租户',{exact:true}).fill('family:A');await page.getByLabel('业务用户',{exact:true}).fill('Alice');await page.getByRole('button',{name:'查看该范围资料'}).click();
 await page.getByLabel('资料标题',{exact:true}).fill('Reference');await page.getByLabel('文本或 Markdown 正文',{exact:true}).fill('private evidence');await page.getByRole('button',{name:'导入资料',exact:true}).click();await expect(page.getByRole('status')).toContainText('资料已导入');
 const upload=await page.evaluate(()=>window.calls.find(c=>c.method==='POST'&&c.path.endsWith('/documents')));assert.equal(upload.body.expectedRevision,4);assert.equal(upload.body.document.businessTenant,'family:A');assert.equal(upload.body.document.businessSubject,'Alice');await expect(page.getByLabel('文本或 Markdown 正文',{exact:true})).toHaveValue('');
 await page.getByLabel('检索策略 JSON',{exact:true}).fill(JSON.stringify({id:'menu',revision:1,clientId:'other',libraries:['private']}));await page.getByRole('button',{name:'发布检索策略',exact:true}).click();await expect(page.getByRole('alert')).toContainText('所属应用');assert.equal(await page.evaluate(()=>window.calls.filter(c=>c.method==='POST'&&c.path.endsWith('/retrieval-profiles')).length),0);
 await page.getByLabel('业务用户',{exact:true}).fill('Bob');await expect(page.getByRole('button',{name:'导入资料',exact:true})).toHaveCount(0);
 }finally{await browser?.close();await server.close();}
});
