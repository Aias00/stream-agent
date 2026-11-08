import test from 'node:test';import assert from 'node:assert/strict';import {fileURLToPath} from 'node:url';
import {createServer} from 'vite';import react from '@vitejs/plugin-react';import {chromium,expect} from '@playwright/test';
test('Agent Provider selection stores a pair reference and clearing inherits the default Provider/model',async()=>{
 const fixture={name:'agent-model-fixture',configureServer(server){server.middlewares.use(async(req,res,next)=>{
 if(req.url!=='/fixture.html')return next();const html=await server.transformIndexHtml('/fixture.html',`<!doctype html><div id="root"></div><script type="module">
 import React,{useState} from 'react';import {createRoot} from 'react-dom/client';import {AgentProviderBinding} from '/src/AgentProviderBinding.tsx';window.changes=[];
 const api=async()=>({items:[{id:'fast',revision:1,name:'Fast',enabled:true,providerId:'dedicated',model:'small'},{id:'off',revision:1,name:'Off',enabled:false,providerId:'default',model:'disabled'}],nextCursor:null});
 function App(){const [value,setValue]=useState(null);return React.createElement(AgentProviderBinding,{api,value,onChange:next=>{window.changes.push(next);setValue(next);}});}createRoot(document.getElementById('root')).render(React.createElement(App));</script>`);res.writeHead(200,{'Content-Type':'text/html'});res.end(html);
 });}};
 const server=await createServer({configFile:false,root:fileURLToPath(new URL('../',import.meta.url)),plugins:[react(),fixture],server:{host:'127.0.0.1',port:0},appType:'custom'});let browser;
 try{await server.listen();browser=await chromium.launch({headless:true});const page=await browser.newPage();await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/fixture.html`);const select=page.getByLabel('Agent 专用 Provider');await expect(select).toHaveValue('');await expect(page.locator('option[value="fast"]')).toHaveCount(1);assert.equal(await page.locator('option[value="off"]').evaluate(option=>option.disabled),true);await select.selectOption('fast');await select.selectOption('');assert.deepEqual(await page.evaluate(()=>window.changes),['fast',null]);
 }finally{await browser?.close();await server.close();}
});
