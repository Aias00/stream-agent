import {test,expect} from '@playwright/test';
import {startUnifiedFixture} from '../../scripts/unified-workspace-preview.mjs';
import {capture,contained,fixtureRoutes} from './unified-fixture.js';
let fixture;
test.beforeAll(async()=>{fixture=await startUnifiedFixture();});
test.afterAll(async()=>{await fixture?.server.close();});
for(const width of [1440,1366,1920,1280,390])test(`public root login uses a compact single form at ${width}`,async({page})=>{
 await page.setViewportSize({width,height:width===1920?1080:900});const evidence=await fixtureRoutes(page,{account:false,admin:false});
 await page.goto(fixture.origin+'/?fixture=logged-out');await expect(page.getByRole('heading',{name:'登录 Stream Agent',exact:true})).toBeVisible();
 await expect(page.locator('#login-name')).toBeVisible();await expect(page.locator('#log')).toHaveCount(0);await expect(page.locator('#account-gate h1')).toHaveCount(1);
 const form=page.locator('#account-login');expect(await form.evaluate(e=>e.getBoundingClientRect().width)).toBeLessThanOrEqual(361);
 await expect(page.getByText('验证身份，继续对话。',{exact:true})).toHaveCount(0);await expect(page.locator('.account-gate-card')).toHaveCount(0);
 await capture(page,`public-login-${width}`);await contained(page);expect(evidence.writes).toEqual([]);expect(evidence.errors).toEqual([]);
});
test('restoration hides credentials and history, then returns to the same compact login',async({page})=>{
 const evidence=await fixtureRoutes(page,{account:false,admin:false});let release;const pending=new Promise(resolve=>release=resolve);
 await page.route('**/api/login/session',async route=>{await pending;await route.fulfill({json:{authenticated:false}});});
 try{
  await page.goto(fixture.origin+'/?fixture=logged-out');await expect(page.getByRole('status')).toHaveText('正在恢复工作空间…');
  await expect(page.locator('#login-name')).toBeHidden();await expect(page.locator('#log')).toHaveCount(0);await expect(page.getByRole('link',{name:'Stream Agent 工作空间',exact:true})).toBeVisible();
  release();await expect(page.locator('#login-name')).toBeVisible();await expect(page.locator('.account-restore')).toHaveCount(0);
  expect(evidence.writes).toEqual([]);expect(evidence.errors).toEqual([]);
 }finally{release();}
});
test('in-conversation renewal keeps the compact form and returns to hidden native form state',async({page})=>{
 const evidence=await fixtureRoutes(page,{account:false});
 await page.goto(fixture.origin+'/?fixture=data');
 await expect(page.locator('#log')).toBeVisible();
 await page.evaluate(()=>{
  const current=window.unifiedFixture.getSnapshot();
  window.unifiedFixture.publish({authPrompt:true,authCancellable:true,account:{...current.account,expiresAt:Date.now()+3600000},config:{...current.config,user_login:{enabled:true,oidc:false,externalJwt:true}}});
 });
 const form=page.locator('#account-login');
 await expect(form).toBeVisible();await expect(page.getByRole('heading',{name:'登录你的账户',exact:true})).toBeVisible();
 expect(await form.evaluate(e=>e.getBoundingClientRect().width)).toBeLessThanOrEqual(361);
 await expect(page.getByLabel('账号',{exact:true})).toBeVisible();await expect(page.locator('#cancel-identity')).toBeVisible();
 await expect(page.locator('#log')).toBeVisible();
 await page.evaluate(()=>window.unifiedFixture.publish({authPrompt:false}));
 await expect(form).toBeHidden();expect(evidence.writes).toEqual([]);expect(evidence.errors).toEqual([]);
});
test('mismatched cookie cannot restore another account and switching clears only the expected identity',async({page})=>{
 await fixtureRoutes(page,{account:false,admin:false});await page.addInitScript(()=>sessionStorage.setItem('stream-agent-login-expected','fixture:alice'));
 await page.route('**/api/login/session',route=>route.fulfill({json:{authenticated:true,accountKey:'fixture:bob',csrfToken:'synthetic-proof'}}));
 await page.goto(fixture.origin+'/?fixture=logged-out');await expect(page.getByRole('alert')).toContainText('其他账户');await expect(page.locator('#log')).toHaveCount(0);
 expect(await page.evaluate(()=>window.unifiedFixture.calls.filter(x=>x[0]==='login'))).toEqual([]);
 await page.getByRole('button',{name:'使用其他账户登录',exact:true}).click();await expect(page.getByRole('alert')).toHaveCount(0);
 expect(await page.evaluate(()=>sessionStorage.getItem('stream-agent-login-expected'))).toBe(null);await expect(page.locator('#login-name')).toBeVisible();
});
test('password change retains labels, account binding and CSRF through the public gate',async({page})=>{
 await fixtureRoutes(page,{account:false,admin:false});const requests=[];
 await page.route('**/api/login/password',route=>{requests.push(route.request().postDataJSON());return route.fulfill({json:{passwordChangeRequired:true,accountKey:'fixture:alice',csrfToken:'synthetic-proof'}});});
 await page.route('**/api/login/password/change',route=>{requests.push({body:route.request().postDataJSON(),csrf:route.request().headers()['x-csrf-token']});return route.fulfill({json:{passwordChangeRequired:false,accessToken:'synthetic-access',csrfToken:'synthetic-proof'}});});
 await page.goto(fixture.origin+'/?fixture=logged-out');await page.getByLabel('账号',{exact:true}).fill('alice');await page.getByLabel('密码',{exact:true}).fill('synthetic-old');await page.locator('#account-login-submit').click();
 await expect(page.getByRole('heading',{name:'首次登录：设置新密码',exact:true})).toBeVisible();await expect(page.getByLabel('当前密码',{exact:true})).toHaveValue('');
 await page.getByLabel('当前密码',{exact:true}).fill('synthetic-old');await page.getByLabel('新密码',{exact:true}).fill('synthetic-next');await page.getByLabel('确认新密码',{exact:true}).fill('synthetic-next');await page.locator('#account-login-submit').click();
 await expect(page.locator('#text')).toBeVisible();expect(requests).toEqual([{loginName:'alice',password:'synthetic-old'},{body:{currentPassword:'synthetic-old',newPassword:'synthetic-next',accountKey:'fixture:alice'},csrf:'synthetic-proof'}]);
 expect(await page.evaluate(()=>window.unifiedFixture.calls.filter(x=>x[0]==='login'))).toEqual([['login',true,true]]);
});
