import {adminInventoryCases,openAdminInventory} from './unified-inventory-cases.js';
import {test,expect} from '@playwright/test';
import {startUnifiedFixture} from '../../scripts/unified-workspace-preview.mjs';
import {capture,contained,openNavigation,fixtureRoutes} from './unified-fixture.js';
let fixture;
test.beforeAll(async()=>{fixture=await startUnifiedFixture();});
test.afterAll(async()=>{await fixture?.server.close();});
const sections=[['workbench','工作台'],['agent','Agent 定义'],['capability-gaps','能力需求'],['alerts','告警与自愈记录'],['integrations','应用接入'],['organization','组织与权限组'],['accounts','登录账号'],['users','用户权限'],['quota','资源与配额'],['audit','操作审计']];
for(const width of [1440,1920,1280,390]){
 test(`mail UNKNOWN receipts retain their meaning, identity and navigation at ${width}`,async({page})=>{
  await page.setViewportSize({width,height:width===1920?1080:900});const evidence=await fixtureRoutes(page);await page.goto(fixture.origin+'/settings/mail');
  await expect(page.getByRole('heading',{name:'最近发送记录'})).toBeVisible();await expect(page.getByRole('cell',{name:'结果未知',exact:true})).toBeVisible();
  await expect(page.getByRole('paragraph').filter({hasText:'Google 主邮箱：'}).getByText('alice@example.test',{exact:true})).toBeVisible();expect(await page.evaluate(()=>window.unifiedFixture.calls)).toEqual([]);
  await capture(page,`mail-${width}`);await contained(page);
  await openNavigation(page);const nav=page.locator('.workspace-primary-nav:visible');await expect(nav.getByRole('link',{name:'邮箱与发送',exact:true})).toHaveAttribute('aria-current','page');
  await nav.getByRole('link',{name:/PR 与 Issue 审阅/}).click();await expect(page).toHaveURL(/section=workbench&view=business/);await expect(page.getByRole('heading',{name:'PR 与 Issue 审阅',exact:true})).toBeVisible();
  expect(evidence.writes).toEqual([]);expect(evidence.errors).toEqual([]);expect(evidence.unhandled).toEqual([]);
 });
 test(`admin identity gate cannot be bypassed by a personal login at ${width}`,async({page})=>{
  await page.setViewportSize({width,height:width===1920?1080:900});const evidence=await fixtureRoutes(page,{admin:false});await page.goto(fixture.origin+'/admin/?section=accounts');
  await expect(page.locator('#admin-login-key')).toBeVisible();await expect(page.locator('#admin-nav-accounts')).toHaveCount(0);expect(evidence.reads).not.toContain('/api/admin/console/overview');
  expect(await page.evaluate(()=>window.unifiedFixture.calls)).toEqual([]);await capture(page,`admin-gate-${width}`);await contained(page);expect(evidence.writes).toEqual([]);expect(evidence.errors).toEqual([]);
 });
 for(const [section,title] of sections)test(`inventory ${section}: deep link, refresh and read-only revised content at ${width}`,async({page},testInfo)=>{
  await page.setViewportSize({width,height:width===1920?1080:900});const evidence=await fixtureRoutes(page);await page.goto(fixture.origin+`/admin/?section=${section}&view=monitor`);
  await expect(page.locator('.semi-admin-heading')).toContainText(title);await expect(page.locator('.semi-admin-content')).toBeVisible();await expect(page.getByText('正在载入工作台…',{exact:true})).not.toBeVisible();
  await page.reload();await expect(page.locator('.semi-admin-heading')).toContainText(title);await contained(page);
  await capture(page,`admin-${section}-${width}`);
  // Reachability is separate from populated nested-editor and manual visual acceptance.
  // Unlisted fixture reads still fail; no generic success hides a missing adapter.
  await testInfo.attach('page-coverage',{body:JSON.stringify({section,width,status:'revised-top-level-browser-observation',nestedEditorCoverage:'separate-tests-required',unhandledReads:evidence.unhandled,errors:evidence.errors}),contentType:'application/json'});
  expect(evidence.writes).toEqual([]);expect(evidence.errors).toEqual([]);expect(evidence.unhandled).toEqual([]);
 });
}
for(const state of ['empty','error'])test(`mail ${state} is honest and never sends`,async({page})=>{
 const evidence=await fixtureRoutes(page,{mail:state});await page.goto(fixture.origin+'/settings/mail');
 if(state==='empty')await expect(page.getByText('暂无发送记录。',{exact:true})).toBeVisible();else await expect(page.getByRole('alert')).toContainText('发送记录读取失败');
 await capture(page,`mail-${state}`);expect(evidence.writes).toEqual([]);expect(evidence.errors).toEqual([]);
});
test('mail login gate mounts neither chat nor privileged admin content',async({page})=>{
 const evidence=await fixtureRoutes(page,{account:false,admin:false});await page.goto(fixture.origin+'/settings/mail');await expect(page.getByRole('heading',{name:'请先登录中台账号'})).toBeVisible();
 expect(await page.evaluate(()=>window.unifiedFixture.calls)).toEqual([]);expect(evidence.reads.filter(p=>p.startsWith('/api/login/google/'))).toEqual([]);expect(evidence.writes).toEqual([]);
});
test('admin section history returns to the previous real page instead of resetting to workbench',async({page})=>{
 const evidence=await fixtureRoutes(page);await page.goto(fixture.origin+'/admin/?section=alerts');await page.locator('#admin-nav-capability-gaps').click();await expect(page).toHaveURL(/section=capability-gaps/);await page.goBack();await expect(page.locator('.semi-admin-heading')).toContainText('告警与自愈记录');expect(evidence.writes).toEqual([]);
});

for(const width of [1440,1920,1280,390])test(`shared content preserves form validation, disabling, detail and native dialog focus at ${width}`,async({page})=>{
 await page.setViewportSize({width,height:width===1920?1080:900});const writes=[];page.on('request',request=>{if(request.method()!=='GET')writes.push(request.url());});
 await page.goto(fixture.origin+'/__workspace-components');
 const form=page.getByRole('form',{name:'配置表单'}),name=form.getByLabel('名称');
 await form.getByRole('button',{name:'保存',exact:true}).click();await expect(page.getByRole('status')).toHaveCount(0);await expect(name).toBeFocused();
 await name.fill('跨页保留原生表单语义');await form.getByRole('button',{name:'保存',exact:true}).click();await expect(page.getByRole('status')).toHaveText('已保存：跨页保留原生表单语义');
 await page.getByRole('button',{name:'禁用编辑'}).click();await expect(name).toBeDisabled();await expect(form.getByRole('button',{name:'保存',exact:true})).toBeDisabled();
 await page.getByRole('button',{name:'第二条',exact:true}).click();await expect(page.getByRole('region',{name:'记录详情'}).getByRole('heading',{name:'第二条'})).toBeVisible();
 await expect(page.getByRole('table',{name:'记录表格'}).getByRole('cell',{name:'等待'})).toBeVisible();
 const trigger=page.getByRole('button',{name:'打开确认'});await trigger.click();await expect(page.getByRole('dialog',{name:'确认配置'})).toBeVisible();
 await page.keyboard.press('Escape');await expect(trigger).toBeFocused();await expect(page.getByRole('dialog',{name:'确认配置'})).not.toBeVisible();
 await contained(page);await capture(page,`content-primitives-${width}`);expect(writes).toEqual([]);
});

for(const width of [1440,1920,1280,390])for(const [id,section,title,action] of adminInventoryCases)test(`inventory ${id} populated nested surface at ${width}`,async({page},testInfo)=>{
 await page.setViewportSize({width,height:width===1920?1080:900});const evidence=await fixtureRoutes(page,{populated:true});
 await page.goto(fixture.origin+'/admin/?section='+section);await expect(page.locator('.semi-admin-content')).toBeVisible();
 await openAdminInventory(page,action);
 const heading=action==='routing'?page.getByText(title,{exact:true}):page.getByRole('heading',{name:title,exact:true}).last();
 await expect(heading).toBeVisible();await heading.scrollIntoViewIfNeeded();await contained(page);
 await capture(page,`${id}-${width}`);await testInfo.attach('inventory-coverage',{body:JSON.stringify({id,width,route:page.url(),state:'synthetic-populated',writes:evidence.writes,unhandled:evidence.unhandled}),contentType:'application/json'});
 expect(evidence.writes).toEqual([]);expect(evidence.errors).toEqual([]);expect(evidence.unhandled).toEqual([]);
});

for(const width of [1440,1920,1280,390]){
 test(`personal inventory C01 C02 T01 T02 T03 at ${width}`,async({page})=>{
  await page.setViewportSize({width,height:width===1920?1080:900});const evidence=await fixtureRoutes(page,{populated:true});await page.goto(fixture.origin);
  await expect(page.locator('#text')).toBeVisible();await capture(page,`C01-${width}`);
  await openNavigation(page);await expect(page.getByRole('link',{name:'我的任务',exact:true})).toBeVisible();await capture(page,`C02-${width}`);
  await page.getByRole('link',{name:'我的任务',exact:true}).click();await page.getByRole('button',{name:'查看长期目标',exact:true}).click();
  await expect(page.getByRole('button',{name:'确认目标完成',exact:true})).toBeVisible();await capture(page,`T01-${width}`);
  await page.getByRole('tab',{name:'执行记录',exact:true}).click();await expect(page.getByRole('heading',{name:'整理本周项目进展'})).toBeVisible();await capture(page,`T02-${width}`);
  await page.getByRole('button',{name:'查看详情',exact:true}).click();await expect(page.getByRole('heading',{name:'任务输入',exact:true})).toBeVisible();
  await expect(page.getByText(/未完整上报用量/)).toBeVisible();await capture(page,`T03-${width}`);await contained(page);
  expect(evidence.writes).toEqual([]);expect(evidence.unhandled).toEqual([]);expect(evidence.errors).toEqual([]);
 });
 test(`account inventory C03 C04 T04 S01 through S06 at ${width}`,async({page})=>{
  await page.setViewportSize({width,height:width===1920?1080:900});const evidence=await fixtureRoutes(page,{populated:true});
  await page.goto(fixture.origin+'/__account-surfaces?surface=insights');await expect(page.getByRole('region',{name:'执行详情',exact:true})).toBeVisible();await capture(page,`C03-${width}`);
  await page.goto(fixture.origin+'/__account-surfaces?surface=gap');await expect(page.getByRole('button',{name:'为这个需求起草 Agent',exact:true})).toBeVisible();await capture(page,`T04-${width}`);
  await page.goto(fixture.origin+'/__account-surfaces');await page.getByRole('button',{name:'账号安全',exact:true}).click();await expect(page.getByLabel('当前密码',{exact:true})).toBeVisible();await capture(page,`S01-${width}`);
  await page.getByRole('button',{name:'关闭',exact:true}).click();await page.getByRole('button',{name:'组织协作',exact:true}).click();await expect(page.getByRole('dialog',{name:'组织协作',exact:true})).toBeVisible();await capture(page,`S02-${width}`);
  const dialog=page.getByRole('dialog',{name:'组织协作',exact:true});await dialog.getByRole('button',{name:'林溪 · alice',exact:true}).click();await expect(dialog.getByLabel('显示名称',{exact:true})).toBeVisible();await capture(page,`S03-members-${width}`);await dialog.getByRole('button',{name:'角色',exact:true}).click();await dialog.getByLabel('租户权限组',{exact:true}).selectOption('member');await expect(dialog.getByLabel('角色名称',{exact:true})).toBeVisible();await capture(page,`S03-${width}`);
  await dialog.getByRole('button',{name:'账号',exact:true}).click();await expect(dialog.getByRole('heading',{name:'登录账号',exact:true})).toBeVisible();await dialog.getByRole('button',{name:'林溪 · alice',exact:true}).click();await expect(dialog.getByRole('button',{name:'保存账号资料',exact:true})).toBeVisible();await capture(page,`S04-${width}`);
  await dialog.getByRole('button',{name:'审计',exact:true}).click();await expect(dialog.getByRole('heading',{name:'组织管理审计',exact:true})).toBeVisible();await capture(page,`S05-${width}`);
  await dialog.getByRole('button',{name:'知识库',exact:true}).click();await expect(dialog.getByRole('heading',{name:'共享知识库',exact:true})).toBeVisible();await dialog.getByLabel('选择知识库',{exact:true}).selectOption('handbook');await capture(page,`S06-${width}`);await contained(page);
  expect(evidence.writes).toEqual([]);expect(evidence.unhandled).toEqual([]);expect(evidence.errors).toEqual([]);
 });
 test(`login and callback compatibility C04 S08 at ${width}`,async({page})=>{
  await page.setViewportSize({width,height:width===1920?1080:900});const evidence=await fixtureRoutes(page,{account:false,admin:false});
  await page.goto(fixture.origin+'/__account-surfaces?surface=login&login_error=oidc');await expect(page.getByLabel('账号',{exact:true})).toBeVisible();await expect(page.getByRole('alert')).toContainText('企业登录未完成');
  await capture(page,`C04-${width}`);await capture(page,`S08-${width}`);await contained(page);expect(evidence.writes).toEqual([]);expect(evidence.errors).toEqual([]);
 });
 test(`mail inventory M01 through M05 at ${width}`,async({page})=>{
  await page.setViewportSize({width,height:width===1920?1080:900});const evidence=await fixtureRoutes(page);await page.goto(fixture.origin+'/settings/mail');
  for(const [id,title] of [['M01','Gmail 连接'],['M02','发件地址'],['M03','最近发送记录']]){await expect(page.getByRole('heading',{name:title,exact:true})).toBeVisible();await capture(page,`${id}-${width}`);}
  await page.goto(fixture.origin+'/__account-surfaces?surface=mail-compose');await expect(page.getByRole('button',{name:'发送邮件',exact:true})).toBeVisible();await page.getByText('更多',{exact:true}).click();await capture(page,`M04-${width}`);
  await page.getByRole('button',{name:'发送邮件',exact:true}).click();await expect(page.getByRole('dialog',{name:'发送邮件',exact:true})).toBeVisible();await page.getByLabel('邮件收件人',{exact:true}).fill('receiver@example.test');
  await expect(page.getByRole('button',{name:'预览并确认邮件',exact:true})).toBeEnabled();await capture(page,`M05-${width}`);await contained(page);
  expect(evidence.writes).toEqual([]);expect(evidence.unhandled).toEqual([]);expect(evidence.errors).toEqual([]);
 });
 test(`review inventory R01 through R03 at ${width}`,async({page})=>{
  await page.setViewportSize({width,height:width===1920?1080:900});const evidence=await fixtureRoutes(page,{populated:true});await page.goto(fixture.origin+'/admin/?section=workbench&view=business');
  await expect(page.getByRole('heading',{name:'PR 与 Issue 审阅',exact:true})).toBeVisible();await expect(page.getByRole('button',{name:/fixture\/repository #12/})).toBeVisible();await capture(page,`R01-${width}`);
  await page.getByRole('button',{name:/fixture\/repository #12/}).click();await expect(page.getByLabel('审阅事项人工回答',{exact:true})).toBeVisible();await page.getByLabel('审阅事项人工回答',{exact:true}).fill('仅准备回答，不提交');await capture(page,`R02-${width}`);
  await page.getByText('任务统计与消耗',{exact:true}).click();await expect(page.getByRole('region',{name:'审阅任务汇总',exact:true})).toBeVisible();await capture(page,`R03-${width}`);await contained(page);
  expect(evidence.writes).toEqual([]);expect(evidence.unhandled).toEqual([]);expect(evidence.errors).toEqual([]);
 });
 test(`compatibility inventory R04 S07 A00 at ${width}`,async({page})=>{
  await page.setViewportSize({width,height:width===1920?1080:900});let nativeWrites=0;
  await page.route('**/reviews/api/**',route=>{if(route.request().method()!=='GET'){nativeWrites++;return route.fulfill({status:409,json:{code:'FIXTURE_WRITES_FORBIDDEN'}});}const p=new URL(route.request().url()).pathname;return route.fulfill({json:p.endsWith('/session')?{csrf:'fixture-proof'}:p.endsWith('/items')?{items:[],automatic_reviews:false}:{generated_at:1700000000,items_count:0,current_head_published_items:0,latest_item_states:{},usage:{known_total_tokens:0,missing_usage_calls:0,uncached_tasks:0,complete:true},retry_usage:{known_total_tokens:0},repositories:[],failures:[],rankings:[]}});});
  await page.goto(fixture.origin+'/reviews/');await expect(page.locator('#workspace')).toBeVisible();await expect(page.locator('#items')).toContainText('尚无收集记录');await capture(page,`R04-${width}`);await contained(page);expect(nativeWrites).toBe(0);
  // Invitation validation is a read expressed by the existing POST protocol; never accept an invitation.
  const invitePaths=[];await page.route('**/api/login/invitation**',route=>{invitePaths.push(new URL(route.request().url()).pathname);return route.fulfill({json:{tenant:'fixture-org',loginName:'alice',displayName:'林溪'}});});
  await page.goto(fixture.origin+'/invite.html#'+'x'.repeat(43));await expect(page.locator('#invite-form')).toBeVisible();expect(new URL(page.url()).hash).toBe('');await capture(page,`S07-${width}`);await contained(page);expect(invitePaths).toEqual(['/api/login/invitation']);
  await fixtureRoutes(page,{admin:false});await page.goto(fixture.origin+'/admin/');await expect(page.locator('#admin-login-key')).toBeVisible();await capture(page,`A00-${width}`);await contained(page);
 });
}
