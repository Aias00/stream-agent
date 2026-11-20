import {test,expect} from '@playwright/test';
import {capture,contained} from './unified-fixture.js';
import {startBuiltFixture} from '../../scripts/arco-fixture-server.mjs';
let server,origin;
test.beforeAll(async()=>{const fixture=await startBuiltFixture();server=fixture.server;origin=fixture.origin;});
test.afterAll(async()=>{await server?.close();});

for(const width of [1440,1366,390])test(`keyboard manual Agent bypass retains draft and pending audio, accepting exactly one text ${width}`,async({page})=>{
 await page.setViewportSize({width,height:width===1366?768:900});
 let routes=0,sessions=0,commands=[];
 await page.route('**/*',r=>new URL(r.request().url()).origin===origin?r.fallback():r.abort());
 await page.route('**/api/**',r=>r.fulfill(new URL(r.request().url()).pathname==='/api/login/session'?{json:{authenticated:true,uiRole:'ordinary-user',capabilities:{platformManagement:false,businessWorkspace:true},accountKey:'a'.repeat(64),displayName:'合成用户'}}:{status:404,json:{error:'fixture_only'}}));
 await page.route('**/api/account/tasks/route',r=>{routes++;return r.fulfill({json:{action:'CLARIFY',question:'自动分派暂时不可用',source:'MODEL_TIMEOUT',reasonCode:'MODEL_TIMEOUT',agentId:'',sessionId:'',runId:'',confidence:0,callId:''}});});
 await page.route('**/mock/sessions',r=>{sessions++;return r.fulfill({json:{session_id:'22222222-2222-4222-8222-222222222222',agent_id:r.request().postDataJSON().agentId}});});
 await page.route('**/mock/commands',r=>{commands.push(r.request().postDataJSON());return r.fulfill({json:{accepted:true}});});
 await page.goto(origin+'/__recovery-test');await expect(page.locator('#status')).toContainText('已连接');
 await page.locator('#text').fill('keyboard fixture draft');await page.locator('#text').press('Enter');
 await expect(page.getByText('自动分派暂时不可用',{exact:true})).toBeVisible();await expect(page.locator('#text')).toHaveValue('keyboard fixture draft');
 await expect.poll(()=>page.evaluate(()=>window.fixture.controller.getSnapshot().routingSubmitting)).toBe(false);await expect(page.locator('#send')).toBeEnabled();
 await page.evaluate(()=>{window.fixture.state.pending.push({type:'audio.end',command_id:'existing-audio',client_seq:99,audio:new Uint8Array([1,2,3,4]).buffer});});
 await capture(page,`C12-${width}-light`);await page.getByRole('button',{name:'切换暗色模式',exact:true}).click();await capture(page,`C12-${width}-dark`);await page.getByRole('button',{name:'切换亮色模式',exact:true}).click();await contained(page);
 await page.locator('#routing-target').focus();await expect(page.locator('#routing-target')).toBeFocused();// macOS Chromium native selects use character typeahead; insertText for Chinese bypasses it.
 await page.keyboard.press('Enter');await page.keyboard.press('ArrowDown');await page.keyboard.press('ArrowDown');await page.keyboard.press('ArrowDown');await page.keyboard.press('Enter');await expect(page.locator('#routing-target')).toHaveAttribute('data-value','agent:reviewer');
 await page.locator('#text').focus();await page.keyboard.press('Enter');
 await expect.poll(()=>commands.length).toBe(1);await expect(page.locator('#text')).toHaveValue('');
 expect(routes).toBe(1);expect(sessions).toBe(1);expect(commands[0]).toMatchObject({type:'text.submit',text:'keyboard fixture draft'});
 const retained=await page.evaluate(()=>window.fixture.state.pending.map(p=>({type:p.type,id:p.command_id,seq:p.client_seq,bytes:p.audio?[...new Uint8Array(p.audio)]:[]})));
 expect(retained).toEqual([{type:'audio.end',id:'existing-audio',seq:99,bytes:[1,2,3,4]}]);
});
