import {test,expect} from '@playwright/test';
import {spawn} from 'node:child_process';
import {writeFileSync,rmSync} from 'node:fs';
import net from 'node:net';
let server,origin;const fixture='frontend/.routing-flow-test.html';
test.beforeAll(async()=>{
 const socket=net.createServer();await new Promise(r=>socket.listen(0,'127.0.0.1',r));const port=socket.address().port;await new Promise(r=>socket.close(r));origin=`http://127.0.0.1:${port}`;
 writeFileSync(fixture,`<div id="root"></div><script type="module">
 import React from 'react';import {createRoot} from 'react-dom/client';import {RoutingFlow} from '/src/RoutingFlow.tsx';
 window.calls=0;window.outcome='DISPATCHED';window.noRecords=false;
 const controller={getRunRouting:async(id,{signal})=>{window.calls++;return {data:{run_id:id,total:window.noRecords?0:1,truncated:false,upstream_resolution:'not_reported',calls:window.noRecords?[]:[{call_id:'call-1',agent_id:'reviewer',route_id:'free-group',provider_label:'compatible gateway',model_name:'free',protocol:'openai-chat',execution_epoch:1,admitted_at:1000,first_text_at:0,finished_at:window.outcome==='DISPATCHED'?0:2000,state:window.outcome}]}};}};
 const root=createRoot(document.getElementById('root'));window.render=(status='RUNNING')=>root.render(React.createElement(RoutingFlow,{controller,run:{id:'run-1',status},ready:true}));window.render();
 </script>`);
 server=spawn(process.execPath,['node_modules/vite/bin/vite.js','--config','frontend/vite.config.ts','--port',String(port),'--strictPort'],{stdio:'ignore'});
 await expect.poll(async()=>{try{return(await fetch(origin+'/.routing-flow-test.html')).status;}catch{return 0;}}).toBe(200);
});
test.afterAll(()=>{server?.kill();rmSync(fixture,{force:true});});
test('only real active paths animate; terminal paths stop; closing stops polling',async({page})=>{
 await page.goto(origin+'/.routing-flow-test.html');expect(await page.evaluate(()=>window.calls)).toBe(0);
 await page.locator('summary').click();await expect(page.locator('[data-state=DISPATCHED]')).toHaveCount(1);
 await expect(page.locator('.routing-wire path').first()).toHaveCSS('animation-name','routing-flow-dash');
 await page.evaluate(()=>{window.outcome='COMPLETED';window.render('COMPLETED');});
 await expect(page.locator('[data-state=COMPLETED]')).toHaveCount(1);await expect(page.locator('.routing-wire path').first()).toHaveCSS('animation-name','none');
 await page.locator('summary').click();const count=await page.evaluate(()=>window.calls);await page.waitForTimeout(2700);expect(await page.evaluate(()=>window.calls)).toBe(count);
});
test('mobile respects reduced motion and missing historical evidence',async({page})=>{
 await page.setViewportSize({width:390,height:844});await page.emulateMedia({reducedMotion:'reduce'});await page.goto(origin+'/.routing-flow-test.html');await page.locator('summary').click();
 await expect(page.locator('.routing-wire path').first()).toHaveCSS('animation-name','none');expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
 await page.screenshot({path:'/tmp/stream-agent-routing-mobile.png',fullPage:true});
 await page.evaluate(()=>{window.noRecords=true;window.render('COMPLETED');});await expect(page.getByText('暂无路由记录。历史任务不会按当前配置补绘。')).toBeVisible();
});
