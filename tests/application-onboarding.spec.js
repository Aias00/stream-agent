import {test,expect} from '@playwright/test';
import {spawn} from 'node:child_process';import {writeFileSync,rmSync} from 'node:fs';import net from 'node:net';
let server,origin;const fixture='frontend/.onboarding-test.html';
test.beforeAll(async()=>{const socket=net.createServer();await new Promise(r=>socket.listen(0,'127.0.0.1',r));const port=socket.address().port;await new Promise(r=>socket.close(r));origin=`http://127.0.0.1:${port}`;
writeFileSync(fixture,`<div id="root"></div><script type="module">import React from 'react';import {createRoot} from 'react-dom/client';import {ApplicationOnboarding} from '/src/ApplicationOnboarding.tsx';const api=async(path,options={})=>{const response=await fetch('/fixture'+path,options);if(!response.ok)throw Error('transport error');return response.json();};createRoot(document.getElementById('root')).render(React.createElement(React.StrictMode,null,React.createElement(ApplicationOnboarding,{api,onCreated:()=>{}})));</script>`);
server=spawn(process.execPath,['node_modules/vite/bin/vite.js','--config','frontend/vite.config.ts','--port',String(port),'--strictPort'],{stdio:'ignore'});await expect.poll(async()=>{try{return(await fetch(origin+'/.onboarding-test.html')).status;}catch{return 0;}}).toBe(200);});
test.afterAll(()=>{server?.kill();rmSync(fixture,{force:true});});
test('new business preview, provision, explicit key issuance and credential-free example',async({page})=>{
const writes=[];let provisions=0;
await page.route('**/fixture/**',async r=>{const path=new URL(r.request().url()).pathname;if(path.endsWith('/execution-definitions'))return r.fulfill({json:{items:[{enabled:true,definition:{publication:{id:'answer',version:'1',mode:'SINGLE_AGENT',inputSchema:{type:'object'},limits:{deadlineSeconds:120}}}}],nextCursor:null}});
if(path.endsWith('/defaults'))return r.fulfill({json:{maxPending:16,maxRunning:4,requestsPerMinute:60,dailyTokens:1000000,maxTaskSeconds:120}});
writes.push(path);if(path.endsWith('/keys'))return r.fulfill({json:{apiKey:'fixture-secret-do-not-export'}});const b=r.request().postDataJSON();if(!path.endsWith('/preview')){provisions++;if(provisions===1)return r.abort();}
return r.fulfill({json:{client:{...b,revision:1},capabilityId:b.capabilityId,capabilityVersion:b.capabilityVersion,mode:'SINGLE_AGENT',executionGrants:['answer@1'],leafGrants:['text@1'],scopes:['tasks:create','tasks:read'],checks:['输入符合 Schema'],notes:['未调用模型或业务工具'],replayed:provisions>1}});});
await page.goto(origin+'/.onboarding-test.html');await page.getByRole('button',{name:'开始接入新业务'}).click();await page.getByLabel('业务应用 ID').fill('new-business');await page.getByLabel('业务名称').fill('Business');await page.getByLabel('复用执行能力').selectOption('answer@1');
await page.getByRole('button',{name:'检查接入配置'}).click();await expect(page.getByText('确认接入范围')).toBeVisible();expect(writes).toHaveLength(1);
await page.getByRole('button',{name:'创建应用并授权'}).click();await expect(page.getByRole('button',{name:'核对并重试同一配置'})).toBeVisible();await page.getByRole('button',{name:'核对并重试同一配置'}).click();await expect(page.getByText('应用已接入',{exact:true})).toBeVisible();
await page.getByRole('button',{name:'签发 API Key',exact:true}).click();await expect(page.getByLabel('新业务 API Key')).toHaveAttribute('type','password');
await expect(page.locator('pre').last()).toContainText('/api/v3/tasks');await expect(page.locator('pre').last()).not.toContainText('fixture-secret');await expect(page.locator('pre').last()).toContainText('X-Agent-Subject');
expect(await page.evaluate(()=>JSON.stringify({...localStorage,...sessionStorage}))).not.toContain('fixture-secret');await page.getByRole('button',{name:'已保存，清除凭证'}).click();await expect(page.getByLabel('新业务 API Key')).toHaveCount(0);await expect(page.getByRole('button',{name:'签发 API Key',exact:true})).toBeDisabled();
});
