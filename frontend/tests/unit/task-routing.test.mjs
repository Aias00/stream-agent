import {choose as chooseArco,options as selectOptions} from '../arco-select.mjs';
import test from 'node:test';import assert from 'node:assert/strict';import {fileURLToPath} from 'node:url';
import {createServer} from 'vite';import react from '@vitejs/plugin-react';import {chromium,expect} from '@playwright/test';
test('routing console publishes immutable rules, uses CAS binding and only previews tasks',async()=>{
 const fixture={name:'routing-fixture',configureServer(server){server.middlewares.use(async(req,res,next)=>{
 if(req.url!=='/fixture.html')return next();
 const html=await server.transformIndexHtml('/fixture.html',`<!doctype html><div id="root"></div><script type="module">
 import React from 'react';import {createRoot} from 'react-dom/client';import {TaskRoutingAdmin} from '/src/TaskRoutingAdmin.tsx';
 import {AdminApiError} from '/src/admin-api.ts';window.calls=[];let binding=null;const policies=[];
 const api=async(path,options={})=>{const body=options.body?JSON.parse(options.body):undefined;window.calls.push({path,method:options.method||'GET',body});
 if(path.endsWith('/keys'))return {items:[{id:'key-1',revoked:false,expiresAt:Date.now()+600000,scopes:['tasks:create']}]};
 if(path.endsWith('/policies')){if(options.method==='POST'){policies.push({policy_id:body.id,policy_version:body.version,enabled:true,policy_hash:'a'.repeat(64)});return {policy:body,hash:'a'.repeat(64),enabled:true};}return {items:policies};}
 if(path.endsWith('/binding')){if(options.method==='PUT'){if(body.revision!==(binding?.revision||0))throw new AdminApiError(409,'REVISION_CONFLICT');binding={...body,revision:body.revision+1};return binding;}if(!binding)throw new AdminApiError(404,'ROUTE_BINDING_NOT_FOUND');return binding;}
 if(path.endsWith('/preview'))return {decision:{outcome:'SELECTED',target:{id:'review',version:'1'}},mode:'SHADOW'};
 if(path.endsWith('/history'))return {items:[]};throw new Error('unexpected path '+path);
 };createRoot(document.getElementById('root')).render(React.createElement(TaskRoutingAdmin,{api,clientId:'alpha'}));</script>`);res.writeHead(200,{'Content-Type':'text/html'});res.end(html);
 });}};
 const server=await createServer({configFile:false,root:fileURLToPath(new URL('../../',import.meta.url)),plugins:[react(),fixture],server:{host:'127.0.0.1',port:0},appType:'custom'});let browser;
 try{await server.listen();browser=await chromium.launch({headless:true});const page=await browser.newPage();const errors=[];page.on('pageerror',e=>errors.push(e.message));await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/fixture.html`);
 await page.getByText('发布规则版本',{exact:true}).click();await page.getByRole('button',{name:'发布路由版本',exact:true}).click();await expect(page.getByRole('status')).toContainText('尚未改变活动绑定');
 await page.getByRole('button',{name:'保存路由绑定',exact:true}).click();await expect(page.getByRole('status')).toContainText('修订 1 · SHADOW');
 await chooseArco(page.getByLabel('应用 Key ID（不需要密钥正文）'),'key-1');await page.getByRole('button',{name:'只评估路由',exact:true}).click();await expect(page.getByLabel('路由试跑结果')).toContainText('SELECTED');
 const calls=await page.evaluate(()=>window.calls);assert.equal(calls.filter(c=>c.path.endsWith('/policies')&&c.method==='POST').length,1);assert.equal(calls.find(c=>c.path.endsWith('/binding')&&c.method==='PUT').body.revision,0);assert.equal(calls.find(c=>c.path.endsWith('/preview')).body.keyId,'key-1');assert.equal(calls.some(c=>c.path.includes('dispatch')||c.path.endsWith('/tasks')),false);assert.deepEqual(errors,[]);
 }finally{await browser?.close();await server.close();}
});
