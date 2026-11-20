import {test,expect} from '@playwright/test';
import {startBuiltFixture} from '../../scripts/arco-fixture-server.mjs';
import {capture,contained} from './unified-fixture.js';
import {readFile,writeFile,mkdir} from 'node:fs/promises';
import {resolve} from 'node:path';
let fixture;test.beforeAll(async()=>{fixture=await startBuiltFixture({production:true});});test.afterAll(async()=>fixture?.server.close());
const accountKey='a'.repeat(64);const delay=ms=>new Promise(r=>setTimeout(r,ms));
for(const rtt of [80,1000])for(const cookie of [false,true])test(`production bootstrap ${cookie?'cookie':'password'} at seeded ${rtt}ms RTT`,async({page})=>{
 const errors=[],requests=[],unknown=[],assets=[];let authenticated=cookie,closed=false;const zero=Date.now();
 page.on('pageerror',e=>errors.push(e.message));page.on('request',r=>{const u=new URL(r.url());if(u.pathname.startsWith('/assets/'))assets.push(u.pathname);});
 await page.addInitScript(()=>{window.idbOpens=[];const open=indexedDB.open.bind(indexedDB);indexedDB.open=(...args)=>{window.idbOpens.push(performance.now());return open(...args);};});
 await page.route('**/*',route=>new URL(route.request().url()).origin===fixture.origin?route.fallback():route.abort('blockedbyclient'));
 await page.route('**/api/**',async route=>{const request=route.request(),p=new URL(request.url()).pathname,record={path:p,method:request.method(),start:Date.now()-zero};requests.push(record);await delay(rtt);if(closed)return;
 const identity={authenticated:true,unifiedLogin:true,uiRole:'ordinary-user',capabilities:{platformManagement:false,businessWorkspace:true},tenant:'fixture-org',user:'alice',displayName:'合成用户',accountKey,csrfToken:'fixture-csrf',expiresAt:Date.now()+3600000,passwordChangeRequired:false};let data;
 if(p==='/api/config')data={mode:'fixture',auth_required:true,account_channels:true,account_history:true,server_tts:false,user_login:{enabled:true,externalJwt:false},transport:{connect_timeout_ms:10000,heartbeat_interval_ms:60000}};
 else if(p==='/api/login/session')data=authenticated?identity:{authenticated:false};
 else if(p==='/api/login/password'){authenticated=true;data={...identity,accessToken:'fixture-access'};}
 else if(p==='/api/login/token')data={...identity,accessToken:'fixture-access'};
 else if(p==='/api/identity')data=identity;
 else if(p==='/api/sessions')data={session_id:'fixture-session-1',resume_token:'fixture-resume',client_stream_id:'fixture-stream',agent_id:'default'};
 else if(p==='/api/account/conversations'){await delay(3000);if(closed)return;data={items:[],next_cursor:''};}
 else if(p==='/api/account/conversations/fixture-session-1/agents')data={agents:[{id:'default',name:'通用助手'}],session_agent_id:'default'};
 else if(p.endsWith('/open'))data={connection_epoch:1,expected_client_seq:1,accepted_command_ids:[]};
 else if(p.endsWith('/events')){await delay(2500);if(closed)return;record.end=Date.now()-zero;return route.fulfill({status:200,contentType:'text/event-stream',body:': synthetic keepalive\n\n'}).catch(()=>{});}
 else if(p.endsWith('/ack'))data={ok:true};
 else {unknown.push(p);return route.fulfill({status:501,json:{error:'unlisted_fixture_request'}});}
 record.end=Date.now()-zero;return route.fulfill({json:data}).catch(()=>{});
 });
 await page.goto(fixture.origin);if(!cookie){await expect(page.locator('#login-name')).toBeVisible();expect(await page.evaluate(()=>window.idbOpens)).toEqual([]);expect(assets.some(a=>/\/App-|\/Admin-|Monaco/i.test(a))).toBe(false);await page.locator('#login-name').fill('alice');await page.locator('#login-password').fill('synthetic-password');await page.locator('#account-login-submit').click();}
 await expect(page.locator('#send')).toBeEnabled({timeout:12000});const composer=Date.now()-zero;
 const bootstrap=requests.filter(r=>r.path.endsWith('/agents')||r.path.endsWith('/open')||r.path==='/api/account/conversations');expect(bootstrap).toHaveLength(3);expect(Math.max(...bootstrap.map(r=>r.start))-Math.min(...bootstrap.map(r=>r.start))).toBeLessThan(250);
 const history=requests.find(r=>r.path==='/api/account/conversations');expect(history.end??Infinity).toBeGreaterThan(composer);
 const identity=await page.evaluate(()=>performance.getEntriesByType('resource').find(r=>new URL(r.name).pathname==='/api/identity')?.responseEnd);const opens=await page.evaluate(()=>window.idbOpens);expect(opens.length).toBeGreaterThan(0);expect(Math.min(...opens)).toBeGreaterThanOrEqual(identity-5);
 expect(requests.filter(r=>r.path==='/api/login/password')).toHaveLength(cookie?0:1);expect(unknown).toEqual([]);expect(errors).toEqual([]);await capture(page,`P-${cookie?'cookie':'password'}-${rtt}`);
 const file=resolve('../docs/evidence/arco-unification/performance.json');let samples=[];try{samples=JSON.parse(await readFile(file,'utf8'));}catch{}samples=samples.filter(s=>!(s.rtt===rtt&&s.cookie===cookie));samples.push({rtt,cookie,composer,bootstrapStartSpread:Math.max(...bootstrap.map(r=>r.start))-Math.min(...bootstrap.map(r=>r.start)),requests,idbOpens:opens,identityResponseEnd:identity,assets,errors,unknown});await writeFile(file,JSON.stringify(samples,null,2)+'\n');closed=true;
});
for(const width of [1440,1366,390])test(`I01 I02 invitation uses built Arco form, validates secret lifecycle ${width}`,async({page})=>{
 await page.setViewportSize({width,height:width===1366?768:900});const requests=[],errors=[];await page.addInitScript(()=>{window.cspViolations=[];document.addEventListener('securitypolicyviolation',e=>window.cspViolations.push({directive:e.violatedDirective,blocked:e.blockedURI}));});page.on('pageerror',e=>errors.push(e.message));await page.route('**/api/login/invitation**',route=>{const p=new URL(route.request().url()).pathname;requests.push({path:p,method:route.request().method()});return route.fulfill({json:p.endsWith('/accept')?{accepted:true}:{tenant:'fixture-org',loginName:'invitee',displayName:'被邀请用户'}});});
 await page.goto(fixture.origin+'/invite.html#'+'a'.repeat(43));await expect(page.getByRole('button',{name:'接受邀请并设置密码',exact:true})).toBeVisible();expect(new URL(page.url()).hash).toBe('');await page.locator('#invite-password').fill('synthetic-password');await page.locator('#invite-confirm').fill('mismatch');await page.getByRole('button',{name:'接受邀请并设置密码',exact:true}).click();await expect(page.getByRole('alert')).toContainText('两次密码须一致');expect(requests).toHaveLength(1);await capture(page,`I01-${width}-light`);await page.locator('#invite-confirm').fill('synthetic-password');await page.getByRole('button',{name:'接受邀请并设置密码',exact:true}).click();await expect(page.getByText('密码已设置',{exact:true})).toBeVisible();expect(requests.filter(r=>r.path.endsWith('/accept'))).toHaveLength(1);expect(errors).toEqual([]);expect(await page.evaluate(()=>window.cspViolations)).toEqual([]);await capture(page,`I02-${width}-light`);await contained(page);
});
test('I03 invalid invitation and I04 unavailable invitation do not display a password form',async({page})=>{
 await page.goto(fixture.origin+'/invite.html');await expect(page.getByRole('alert')).toContainText('邀请链接不完整');await expect(page.locator('#invite-form')).toHaveCount(0);await capture(page,'I03-1440-light');await page.route('**/api/login/invitation',route=>route.fulfill({status:503,json:{error:'temporary'}}));await page.goto(fixture.origin+'/invite.html#'+'a'.repeat(43));await expect(page.getByRole('alert')).toContainText('服务暂时不可用');await capture(page,'I04-1440-light');
});

test('uncertain production password response locks resubmission until explicit cookie reconciliation',async({page})=>{
 const requests=[],errors=[],unknown=[];page.on('pageerror',e=>errors.push(e.message));await page.addInitScript(()=>{window.idbOpens=[];const original=indexedDB.open.bind(indexedDB);indexedDB.open=(...a)=>{window.idbOpens.push(performance.now());return original(...a);};});
 await page.route('**/*',route=>new URL(route.request().url()).origin===fixture.origin?route.fallback():route.abort());
 await page.route('**/api/**',route=>{const p=new URL(route.request().url()).pathname;requests.push(p);if(p==='/api/config')return route.fulfill({json:{auth_required:true,account_channels:true,account_history:true,user_login:{enabled:true,externalJwt:false},transport:{connect_timeout_ms:10000}}});if(p==='/api/login/session')return route.fulfill({json:{authenticated:false}});if(p==='/api/login/password')return route.fulfill({status:200,contentType:'application/json',body:'{unconfirmed'});unknown.push(p);return route.fulfill({status:501,json:{error:'unexpected_fixture_request'}});});
 await page.goto(fixture.origin);await page.locator('#login-name').fill('alice');await page.locator('#login-password').fill('synthetic-password');await page.locator('#account-login-submit').click();await expect(page.getByRole('alert')).toContainText('响应未确认');await expect(page.locator('#account-login-submit')).toBeDisabled();await expect(page.locator('#login-password')).toHaveValue('');expect(requests.filter(p=>p==='/api/login/password')).toHaveLength(1);expect(await page.evaluate(()=>window.idbOpens)).toEqual([]);await capture(page,'P-uncertain-password');await page.getByRole('button',{name:'检查浏览器登录状态',exact:true}).click();await expect(page.getByRole('alert')).toContainText('再次提交密码须由你手动操作');await expect(page.locator('#account-login-submit')).toBeEnabled();expect(requests.filter(p=>p==='/api/login/password')).toHaveLength(1);expect(unknown).toEqual([]);expect(errors).toEqual([]);
});
test('production channel preparation gates sending while failed history remains recoverable and draft stays intact',async({page})=>{
 let releaseOpen;const gate=new Promise(resolve=>releaseOpen=resolve);const requests=[],errors=[],unknown=[];page.on('pageerror',e=>errors.push(e.message));
 const identity={authenticated:true,unifiedLogin:true,uiRole:'ordinary-user',capabilities:{platformManagement:false,businessWorkspace:true},tenant:'fixture-org',user:'alice',accountKey,csrfToken:'fixture-csrf',expiresAt:Date.now()+3600000};
 await page.route('**/*',route=>new URL(route.request().url()).origin===fixture.origin?route.fallback():route.abort());
 await page.route('**/api/**',async route=>{const p=new URL(route.request().url()).pathname;requests.push({path:p,method:route.request().method()});let data;
 if(p==='/api/config')data={auth_required:true,account_channels:true,account_history:true,user_login:{enabled:true,externalJwt:false},transport:{connect_timeout_ms:10000,heartbeat_interval_ms:60000}};
 else if(p==='/api/login/session'||p==='/api/identity')data=identity;
 else if(p==='/api/login/token')data={...identity,accessToken:'fixture-access'};
 else if(p==='/api/sessions')data={session_id:'fixture-session-1',resume_token:'fixture-resume',client_stream_id:'fixture-stream',agent_id:'default'};
 else if(p==='/api/account/conversations')return route.fulfill({status:503,json:{error:'history_temporarily_unavailable'}});
 else if(p.endsWith('/agents'))data={agents:[{id:'default',name:'通用助手'}],session_agent_id:'default'};
 else if(p.endsWith('/open')){await gate;data={connection_epoch:1,expected_client_seq:1,accepted_command_ids:[]};}
 else if(p.endsWith('/events'))return route.fulfill({status:200,contentType:'text/event-stream',body:': fixture keepalive\n\n'});
 else if(p.endsWith('/ack'))data={ok:true};
 else{unknown.push(p);return route.fulfill({status:501,json:{error:'unexpected_fixture_request'}});}
 return route.fulfill({json:data}).catch(()=>{});
 });
 try{await page.goto(fixture.origin);await expect(page.locator('#text')).toBeVisible();await expect.poll(()=>requests.some(r=>r.path.endsWith('/open'))).toBe(true);await expect(page.locator('#send')).toBeDisabled();await page.locator('#text').fill('通道准备期间保留的草稿');await page.locator('#text').press('Enter');expect(requests.filter(r=>r.path.endsWith('/commands'))).toEqual([]);await expect(page.locator('#text')).toHaveValue('通道准备期间保留的草稿');releaseOpen();await expect(page.locator('#send')).toBeEnabled();await expect(page.locator('#text')).toHaveValue('通道准备期间保留的草稿');await expect(page.getByText('历史同步暂不可用，可点击重试',{exact:false})).toBeVisible();await capture(page,'P-channel-barrier-history-failure');expect(unknown).toEqual([]);expect(errors).toEqual([]);}finally{releaseOpen();}
});

test('I05 expired invitation response never exposes a password form or retries acceptance',async({page})=>{
 const reads=[],errors=[];page.on('pageerror',e=>errors.push(e.message));await page.route('**/api/login/invitation**',route=>{reads.push({path:new URL(route.request().url()).pathname,method:route.request().method(),body:route.request().postDataJSON()});return route.fulfill({status:410,json:{error:'invitation_expired'}});});await page.goto(fixture.origin+'/invite.html#'+'e'.repeat(43));await expect(page.getByRole('alert')).toContainText('邀请无效、已使用、已过期或授权已变更');await expect(page.locator('#invite-form')).toHaveCount(0);expect(new URL(page.url()).hash).toBe('');expect(reads).toHaveLength(1);expect(reads[0].path).toBe('/api/login/invitation');expect(reads[0].body).toEqual({token:'e'.repeat(43)});expect(errors).toEqual([]);await capture(page,'I05-1440-light');
});
