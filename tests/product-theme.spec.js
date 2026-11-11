import {test,expect} from '@playwright/test';
import {spawn} from 'node:child_process';
import {writeFileSync,rmSync} from 'node:fs';
import net from 'node:net';
let server,origin;const fixture='frontend/.product-theme-test.html';
test.beforeAll(async()=>{
 const socket=net.createServer();await new Promise(r=>socket.listen(0,'127.0.0.1',r));const port=socket.address().port;await new Promise(r=>socket.close(r));origin=`http://127.0.0.1:${port}`;
 writeFileSync(fixture,`<div id="root"></div><script type="module">
 import React from 'react';import {createRoot} from 'react-dom/client';import {Theme} from '@radix-ui/themes';import '@radix-ui/themes/styles.css';import '/src/styles.css';import '/src/admin.css';import '/src/linear-workspace.css';import '/src/product-theme.css';import {UiButton,UiInput,UiTextarea} from '/src/ui.tsx';
 const h=React.createElement;
 createRoot(document.getElementById('root')).render(h(Theme,{appearance:'light',accentColor:'gray',grayColor:'slate',radius:'medium'},h('main',{className:'admin-workspace',style:{display:'block',padding:24}},h('h1',null,'Stream Agent 工作台'),h('form',{onSubmit:e=>{e.preventDefault();document.querySelector('#result').textContent='submitted';}},h('label',null,'任务名称',h(UiInput,{name:'title',required:true})),h('label',null,'任务描述',h(UiTextarea,{name:'description'})),h(UiButton,{className:'admin-button primary'},'发起任务'),h(UiButton,{type:'button',className:'text-action',onClick:()=>document.querySelector('#result').textContent='cancelled'},'取消')),h('p',{id:'result','role':'status'}))));
 </script>`);
 server=spawn(process.execPath,['node_modules/vite/bin/vite.js','--config','frontend/vite.config.ts','--port',String(port),'--strictPort'],{stdio:'ignore'});
 await expect.poll(async()=>{try{return(await fetch(origin+'/.product-theme-test.html')).status;}catch{return 0;}}).toBe(200);
});
test.afterAll(()=>{server?.kill();rmSync(fixture,{force:true});});
for(const width of [1440,390])test(`Radix controls keep native form semantics and fit ${width}px`,async({page})=>{
 await page.setViewportSize({width,height:900});await page.goto(origin+'/.product-theme-test.html');
 await expect(page.getByRole('button',{name:'发起任务'})).toHaveClass(/rt-Button/);
 await expect(page.getByLabel('任务名称')).toHaveClass(/rt-TextFieldInput/);
 await expect(page.getByLabel('任务描述')).toHaveClass(/rt-TextAreaInput/);
 await expect(page.locator('.radix-themes').first()).toHaveAttribute('data-accent-color','gray');
 await page.getByLabel('任务名称').fill('PR review');await page.getByLabel('任务描述').fill('检查执行结果');
 await page.getByRole('button',{name:'发起任务'}).click();await expect(page.getByRole('status')).toHaveText('submitted');
 await page.getByRole('button',{name:'取消'}).click();await expect(page.getByRole('status')).toHaveText('cancelled');
 await expect(page.locator('.radix-themes').first()).toHaveClass(/light/);
 const palette=await page.locator('h1').evaluate(el=>({text:getComputedStyle(el).color,background:getComputedStyle(el.closest('main')).backgroundColor}));expect(palette.text).not.toBe(palette.background);
 expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
 await page.screenshot({path:`/tmp/stream-agent-radix-${width}.png`,fullPage:true});
});
