import {test,expect} from '@playwright/test';
import {startUnifiedFixture} from '../../scripts/unified-workspace-preview.mjs';
import {capture,contained,openNavigation,fixtureRoutes} from './unified-fixture.js';
let fixture;
test.beforeAll(async()=>{fixture=await startUnifiedFixture();});
test.afterAll(async()=>{await fixture?.server.close();});
for(const width of [1440,1366,1920,1280,390]){
 test(`shared conversation and task workspace preserves drafts, history and explicit actions at ${width}`,async({page})=>{
  await page.setViewportSize({width,height:width===1920?1080:900});const evidence=await fixtureRoutes(page);
  await page.goto(fixture.origin);await expect(page.locator('#text')).toBeVisible();await page.locator('#text').fill('尚未发送的项目补充');
  await capture(page,`conversation-${width}`);await contained(page);
  await openNavigation(page);await page.getByRole('link',{name:'我的任务',exact:true}).click();
  await expect(page).toHaveURL(/workspace=tasks/);await expect(page.getByRole('region',{name:'我的任务',exact:true})).toBeVisible();
  await page.getByRole('tab',{name:'执行记录',exact:true}).click();await expect(page.getByRole('heading',{name:'整理本周项目进展'})).toBeVisible();
  await capture(page,`tasks-${width}`);await contained(page);
  expect(await page.evaluate(()=>window.unifiedFixture.calls.filter(x=>!['attach','detach'].includes(x[0])))).toEqual([]);
  await page.goBack();await expect(page.locator('#text')).toHaveValue('尚未发送的项目补充');
  await page.goForward();await expect(page.getByRole('region',{name:'我的任务',exact:true})).toBeVisible();
  await page.reload();await expect(page.getByRole('region',{name:'我的任务',exact:true})).toBeVisible();
  await openNavigation(page);await page.getByRole('link',{name:'对话',exact:true}).click();await page.locator('#text').fill('明确发送一次');await page.locator('#send').click();
  expect(await page.evaluate(()=>window.unifiedFixture.calls.filter(x=>x[0]==='submit'))).toEqual([['submit','明确发送一次']]);
  await expect(page.locator('#pending')).toContainText('本地未确认命令 1');
  expect(evidence.writes).toEqual([]);expect(evidence.errors).toEqual([]);expect(evidence.unhandled).toEqual([]);
 });
}
for(const width of [1440,1366,1920,1280,390])for(const state of ['loading','empty','error','long'])test(`task ${state} state stays visible and does not dispatch work at ${width}`,async({page})=>{
 await page.setViewportSize({width,height:width===1920?1080:900});const evidence=await fixtureRoutes(page,{tasks:state});await page.goto(fixture.origin+'/?workspace=tasks');await page.getByRole('tab',{name:'执行记录',exact:true}).click();
 if(state==='loading')await expect(page.getByText('正在读取任务…',{exact:true})).toBeVisible();
 if(state==='empty')await expect(page.getByText('没有符合条件的任务。',{exact:true})).toBeVisible();
 if(state==='error')await expect(page.getByRole('alert')).toContainText('暂时无法读取任务');
 if(state==='long')await expect(page.locator('.personal-tasks-page h3')).toContainText('项目执行证据与审阅进展'.repeat(60));
 await capture(page,`tasks-${state}-${width}`);evidence.releaseLoading();await contained(page);expect(evidence.writes).toEqual([]);expect(evidence.errors).toEqual([]);
});
test('390px navigation closes on Escape and restores keyboard focus',async({page})=>{
 await page.setViewportSize({width:390,height:844});await fixtureRoutes(page);await page.goto(fixture.origin);const trigger=page.getByRole('button',{name:'打开导航',exact:true});await trigger.click();await expect(page.getByRole('dialog',{name:'工作空间'})).toBeVisible();await page.keyboard.press('Escape');await expect(trigger).toBeFocused();await expect(trigger).toHaveAttribute('aria-expanded','false');
});

test('short desktop rail keeps saved conversations reachable below shared navigation',async({page})=>{
 await page.setViewportSize({width:1280,height:720});const evidence=await fixtureRoutes(page);await page.goto(fixture.origin);await expect(page.locator('#text')).toBeVisible();
 const history=page.locator('.sidebar-middle');await expect(history).toBeVisible();
 expect(await history.evaluate(e=>e.getBoundingClientRect().height)).toBeGreaterThanOrEqual(100);
 const saved=page.locator('button[data-conversation-id]').first();await saved.scrollIntoViewIfNeeded();
 expect(await saved.evaluate(e=>{const r=e.getBoundingClientRect();return e.contains(document.elementFromPoint(r.x+r.width/2,r.y+r.height/2));})).toBe(true);
 await saved.click();await expect(page.locator('#text')).toBeVisible();
 const settings=page.locator('.sidebar-footer .account-menu>summary');await settings.scrollIntoViewIfNeeded();await settings.click();
 await expect(page.locator('.sidebar-footer .account-menu')).toHaveAttribute('open','');
 expect(evidence.writes).toEqual([]);expect(evidence.errors).toEqual([]);
});
