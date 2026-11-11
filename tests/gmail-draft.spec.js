import {test,expect} from '@playwright/test';
import {spawn} from 'node:child_process';
import {writeFileSync,rmSync} from 'node:fs';
import net from 'node:net';
let server,origin;
const fixture='frontend/.gmail-draft-test.html';
test.beforeAll(async()=>{
 const socket=net.createServer();await new Promise(r=>socket.listen(0,'127.0.0.1',r));const port=socket.address().port;await new Promise(r=>socket.close(r));origin=`http://127.0.0.1:${port}`;
 writeFileSync(fixture,`<html><body style="padding-top:260px"><div id="root"></div><script type="module">
 import '/src/styles.css';
 import '@radix-ui/themes/styles.css';
 import '/src/product-theme.css';
 import {Theme} from '@radix-ui/themes';
 document.body.classList.add('radix-themes','light');Object.assign(document.body.dataset,{accentColor:'gray',grayColor:'slate',radius:'medium',scaling:'100%',panelBackground:'solid'});
 import React from 'react';
 import {createRoot} from 'react-dom/client';
 import {GmailDraft} from '/src/GmailDraft.tsx';
 createRoot(document.getElementById('root')).render(React.createElement(Theme,{appearance:'light',accentColor:'gray',grayColor:'slate'},React.createElement(GmailDraft,{subject:'[VOTE] Test',body:'完整正文\\n'.repeat(10000)})));
 </script></body></html>`);
 server=spawn(process.execPath,['node_modules/vite/bin/vite.js','--config','frontend/vite.config.ts','--port',String(port),'--strictPort'],{stdio:'ignore'});
 await expect.poll(async()=>{try{return(await fetch(origin+'/.gmail-draft-test.html')).status;}catch{return 0;}}).toBe(200);
});
test.afterAll(()=>{server?.kill();rmSync(fixture,{force:true});});
async function setup(page,connected=true){
 await page.route('**/api/login/session',r=>r.fulfill({json:{authenticated:true,csrfToken:'proof'}}));
 await page.route('**/api/login/google/senders',r=>r.fulfill({json:{items:[{email:'sender@example.org',primary:true,defaultSender:true}],requiresAuthorization:false}}));
 await page.route('**/api/login/google/status',r=>r.fulfill({json:{enabled:true,connected}}));
 await page.context().route('https://mail.google.com/**',r=>r.fulfill({contentType:'text/html',body:'Gmail drafts fixture'}));
 await page.goto(origin+'/.gmail-draft-test.html');
 await page.getByText('更多',{exact:true}).click();
}
test('opens Gmail only after the complete body is durably accepted',async({page})=>{
 let calls=0,accept;
 await page.route('**/api/login/google/drafts',async route=>{
  calls++;const body=route.request().postDataJSON();expect(body.body).toBe('完整正文\n'.repeat(10000));expect(body.subject).toBe('[VOTE] Test');expect(route.request().headers()['x-csrf-token']).toBe('proof');
  await new Promise(r=>accept=r);await route.fulfill({json:{draftId:'r123'}});
 });
 await setup(page);await expect(page.getByRole('link',{name:'打开 Gmail 草稿箱'})).toHaveCount(0);
 const popup=page.waitForEvent('popup');await page.getByRole('button',{name:'保存邮件并打开 Gmail'}).click();const mailbox=await popup;
 await expect.poll(()=>calls).toBe(1);expect(page.url()).toBe(origin+'/.gmail-draft-test.html');expect(mailbox.url()).toBe('about:blank');accept();
 await expect(mailbox).toHaveURL('https://mail.google.com/mail/#drafts');expect(page.url()).toBe(origin+'/.gmail-draft-test.html');await expect(page.getByRole('button',{name:'草稿已创建'})).toBeDisabled();expect(calls).toBe(1);
});
test('failed creation never opens an empty Gmail compose page',async({page})=>{
 await page.route('**/api/login/google/drafts',r=>r.fulfill({status:502,json:{error:'gmail_draft_outcome_unknown'}}));await setup(page);
 const popups=[];page.on('popup',p=>popups.push(p));await page.getByRole('button',{name:'保存邮件并打开 Gmail'}).click();
 await expect(page.getByRole('status')).toContainText('创建结果尚不确定');expect(page.url()).toBe(origin+'/.gmail-draft-test.html');await expect.poll(()=>popups.every(p=>p.isClosed())).toBe(true);await expect(page.getByRole('link',{name:'打开 Gmail 草稿箱'})).toHaveCount(0);
});

for(const [status,contentType] of [[200,"text/html"],[502,"text/html"],[502,"application/json"]])test(`HTML ${status} (${contentType}) at save keeps the operation uncertain and never creates a second intent`,async({page})=>{
 const ids=[];let attempts=0;
 await page.route('**/api/login/google/drafts',route=>{ids.push(route.request().postDataJSON().operationId);attempts++;return attempts===1?route.fulfill({status,contentType,body:'<!DOCTYPE html><html>private proxy failure</html>'}):route.fulfill({json:{draftId:'existing-draft'}});});
 await setup(page);await page.getByRole('button',{name:'保存邮件并打开 Gmail'}).click();await expect(page.getByRole('status')).toContainText('创建结果尚不确定');await expect(page.getByRole('status')).toContainText(`HTTP ${status}`);await expect(page.locator('body')).not.toContainText('Unexpected token');await expect(page.locator('body')).not.toContainText('private proxy failure');expect(page.url()).toBe(origin+'/.gmail-draft-test.html');
 const popup=page.waitForEvent('popup');await page.getByRole('button',{name:'保存邮件并打开 Gmail'}).click();await expect(await popup).toHaveURL('https://mail.google.com/mail/#drafts');expect(page.url()).toBe(origin+'/.gmail-draft-test.html');expect(ids).toHaveLength(2);expect(ids[0]).toBe(ids[1]);
});

test('an HTML login-session response prevents draft submission',async({page})=>{
 await setup(page);let drafts=0;await expect(page.getByRole('button',{name:'保存邮件并打开 Gmail'})).toBeVisible();
 await page.route('**/api/login/session',r=>r.fulfill({status:503,contentType:'text/html',body:'<!DOCTYPE html><html>Unavailable</html>'}));
 await page.route('**/api/login/google/drafts',r=>{drafts++;return r.fulfill({json:{draftId:'unexpected'}});});
 await page.getByRole('button',{name:'保存邮件并打开 Gmail'}).click();await expect(page.getByRole('status')).toContainText('邮件接入服务暂时不可用');expect(drafts).toBe(0);expect(page.url()).toBe(origin+'/.gmail-draft-test.html');
});


test('blocked popup keeps the conversation and offers a new-tab fallback after saving',async({page})=>{
 await setup(page);await page.evaluate(()=>{window.open=()=>null;});let calls=0;
 await page.route('**/api/login/google/drafts',r=>{calls++;return r.fulfill({json:{draftId:'saved'}});});
 await page.getByRole('button',{name:'保存邮件并打开 Gmail'}).click();await expect(page.getByRole('status')).toContainText('浏览器未允许自动打开新窗口');expect(page.url()).toBe(origin+'/.gmail-draft-test.html');
 const link=page.getByRole('link',{name:'打开 Gmail 草稿箱'});await expect(link).toHaveAttribute('target','_blank');const popup=page.waitForEvent('popup');await link.click();await expect(await popup).toHaveURL('https://mail.google.com/mail/#drafts');expect(calls).toBe(1);
});

async function openSend(page){await setup(page);await page.getByRole('button',{name:'发送邮件',exact:true}).click();await page.getByLabel('邮件收件人',{exact:true}).fill('private@example.org');}
function preview(body){return {...body,from:'sender@example.org',confirmationToken:'confirmation-proof',expiresAt:Date.now()+900000,status:'PREPARED'};}
test('direct send requires frozen preview and explicit confirmation without opening Gmail',async({page})=>{
 const writes=[];const popups=[];page.on('popup',p=>popups.push(p));
 await page.route('**/api/login/google/send/**',r=>{const path=new URL(r.request().url()).pathname,body=r.request().postDataJSON();writes.push({path,body});expect(r.request().headers()['x-csrf-token']).toBe('proof');return r.fulfill({json:path.endsWith('/prepare')?preview(body):{status:'SENT',messageId:'sent123',threadId:'thread123'}});});
 await openSend(page);await expect(page.getByRole('button',{name:'确认发送邮件',exact:true})).toHaveCount(0);await page.getByRole('button',{name:'预览并确认邮件'}).click();await expect(page.getByText('sender@example.org',{exact:true})).toBeVisible();await expect(page.getByLabel('待发送邮件完整正文')).toHaveValue('完整正文\n'.repeat(10000));expect(writes).toHaveLength(1);
 await page.getByRole('button',{name:'确认发送邮件',exact:true}).click();await expect(page.getByRole('status')).toContainText('邮件已通过 Gmail 发送');expect(writes).toHaveLength(2);expect(writes[1].body).toEqual({operationId:writes[0].body.operationId,confirmationToken:'confirmation-proof'});expect(popups).toHaveLength(0);expect(page.url()).toBe(origin+'/.gmail-draft-test.html');await expect(page.getByRole('button',{name:'确认发送邮件',exact:true})).toHaveCount(0);
});
test('changing recipients invalidates the preview and cancellation never sends',async({page})=>{
 let sends=0;await page.route('**/api/login/google/send/**',r=>{if(r.request().url().endsWith('/confirm'))sends++;return r.fulfill({json:preview(r.request().postDataJSON())});});
 await openSend(page);await page.getByRole('button',{name:'预览并确认邮件'}).click();await expect(page.getByText('sender@example.org',{exact:true})).toBeVisible();await page.getByLabel('邮件收件人',{exact:true}).fill('other@example.org');await expect(page.getByRole('button',{name:'确认发送邮件',exact:true})).toHaveCount(0);
 await page.getByRole('button',{name:'预览并确认邮件'}).click();await page.getByRole('button',{name:'取消确认',exact:true}).click();await expect(page.getByRole('button',{name:'确认发送邮件',exact:true})).toHaveCount(0);expect(sends).toBe(0);
});
test('uncertain direct send keeps the original confirmation and blocks edited resend',async({page})=>{
 const confirmations=[];await page.route('**/api/login/google/send/**',r=>{const b=r.request().postDataJSON();if(r.request().url().endsWith('/prepare'))return r.fulfill({json:preview(b)});confirmations.push(b);return r.fulfill({status:502,json:{error:'gmail_send_outcome_unknown'}});});
 await openSend(page);await page.getByRole('button',{name:'预览并确认邮件'}).click();await page.getByRole('button',{name:'确认发送邮件',exact:true}).click();await expect(page.getByRole('status')).toContainText('发送结果尚未确认');await expect(page.getByLabel('邮件收件人',{exact:true})).toBeDisabled();await page.getByRole('button',{name:'核对发送回执'}).click();await expect.poll(()=>confirmations.length).toBe(2);expect(confirmations[0]).toEqual(confirmations[1]);
});


test('verified alias is selected, frozen in preview and change invalidates confirmation',async({page})=>{
 await setup(page);await page.route('**/api/login/google/senders',r=>r.fulfill({json:{items:[{email:'sender@example.org',primary:true},{email:'alias@example.org',primary:false}],requiresAuthorization:false}}));
 let submitted;await page.route('**/api/login/google/send/prepare',r=>{submitted=r.request().postDataJSON();return r.fulfill({json:{...preview(submitted),from:submitted.from}});});
 await page.getByRole('button',{name:'发送邮件',exact:true}).click();await page.getByLabel('邮件发件地址').selectOption('alias@example.org');await page.getByLabel('邮件收件人',{exact:true}).fill('to@example.org');await page.getByRole('button',{name:'预览并确认邮件'}).click();await expect(page.locator('.gmail-send-preview strong').filter({hasText:'alias@example.org'})).toBeVisible();expect(submitted.from).toBe('alias@example.org');
 await page.getByLabel('邮件发件地址').selectOption('');await expect(page.getByRole('button',{name:'确认发送邮件',exact:true})).toHaveCount(0);
});
test('old grant links to standalone settings without requesting extra authorization from the mail card',async({page})=>{
 await setup(page);await page.route('**/api/login/google/senders',r=>r.fulfill({json:{items:[{email:'sender@example.org',primary:true}],requiresAuthorization:true}}));let requests=0;
 await page.route('**/api/login/google/start',r=>{requests++;return r.fulfill({status:500,json:{error:'unexpected'}});});
 await page.getByRole('button',{name:'发送邮件',exact:true}).click();await expect(page.getByRole('link',{name:'管理邮箱与代发地址'})).toHaveAttribute('href','/settings/mail');await expect(page.getByText('请在邮箱设置中补充代发授权。')).toBeVisible();expect(requests).toBe(0);
});

test('revoked alias rejects sending and lets the user prepare another sender',async({page})=>{
 await setup(page);await page.route('**/api/login/google/senders',r=>r.fulfill({json:{items:[{email:'sender@example.org',primary:true},{email:'alias@example.org',primary:false}],requiresAuthorization:false}}));
 await page.route('**/api/login/google/send/prepare',r=>{const b=r.request().postDataJSON();return r.fulfill({json:{...preview(b),from:b.from}});});await page.route('**/api/login/google/send/confirm',r=>r.fulfill({status:403,json:{error:'gmail_sender_not_verified'}}));
 await page.getByRole('button',{name:'发送邮件',exact:true}).click();await page.getByLabel('邮件发件地址').selectOption('alias@example.org');await page.getByLabel('邮件收件人',{exact:true}).fill('to@example.org');await page.getByRole('button',{name:'预览并确认邮件'}).click();await page.getByRole('button',{name:'确认发送邮件',exact:true}).click();await expect(page.getByRole('status')).toContainText('未验证或已被移除');await expect(page.getByLabel('邮件发件地址')).toBeEnabled();await expect(page.getByRole('button',{name:'确认发送邮件',exact:true})).toHaveCount(0);
});


test('new mail uses the account default sender without overriding a manual selection',async({page})=>{
 await setup(page);await page.route('**/api/login/google/senders',r=>r.fulfill({json:{items:[{email:'sender@example.org',primary:true},{email:'alias@example.org',primary:false}],requiresAuthorization:false}}));await page.route('**/api/login/google/preferences',r=>r.fulfill({json:{defaultSender:'alias@example.org',revision:1,stale:false}}));
 await page.getByRole('button',{name:'发送邮件',exact:true}).click();await expect(page.getByLabel('邮件发件地址')).toHaveValue('alias@example.org');
});


test('mail modal closes with Escape, restores focus and retains recipients without sending',async({page})=>{
 let writes=0;await page.route('**/api/login/google/send/**',r=>{writes++;return r.fulfill({status:500,json:{error:'unexpected'}});});await openSend(page);
 const dialog=page.getByRole('dialog',{name:'发送邮件',exact:true});await expect(dialog).toBeVisible();await expect(page.getByLabel('邮件主题')).toHaveValue('[VOTE] Test');await expect(page.getByLabel('邮件正文',{exact:true})).toHaveValue('完整正文\n'.repeat(10000));
 await page.keyboard.press('Escape');await expect(dialog).toHaveCount(0);await expect(page.getByRole('button',{name:'发送邮件',exact:true})).toBeFocused();
 await page.getByRole('button',{name:'发送邮件',exact:true}).click();await expect(page.getByLabel('邮件收件人',{exact:true})).toHaveValue('private@example.org');await page.getByRole('button',{name:'关闭发送邮件'}).click();await expect(dialog).toHaveCount(0);expect(writes).toBe(0);
});
test('pending mail can run with dialog closed and reopening keeps its frozen confirmation',async({page})=>{
 let accept,calls=0;await page.route('**/api/login/google/send/prepare',async r=>{calls++;const b=r.request().postDataJSON();await new Promise(resolve=>accept=resolve);await r.fulfill({json:preview(b)});});await openSend(page);await page.getByRole('button',{name:'预览并确认邮件'}).click();await expect.poll(()=>Boolean(accept)).toBe(true);await expect(page.getByRole('button',{name:'关闭发送邮件'})).toBeEnabled();await page.keyboard.press('Escape');await expect(page.getByRole('dialog',{name:'发送邮件',exact:true})).toHaveCount(0);await expect(page.getByText('邮件正在后台处理，可继续使用页面。')).toBeVisible();await page.getByRole('button',{name:'邮件处理中…',exact:true}).click();accept();await expect(page.getByRole('button',{name:'确认发送邮件',exact:true})).toBeVisible();await page.getByRole('button',{name:'关闭发送邮件'}).click();await page.getByRole('button',{name:'发送邮件',exact:true}).click();await expect(page.getByRole('button',{name:'确认发送邮件',exact:true})).toBeVisible();expect(calls).toBe(1);
});
test('mobile mail modal fits screen and traps keyboard focus',async({page})=>{
 await page.setViewportSize({width:390,height:664});await openSend(page);const dialog=page.getByRole('dialog',{name:'发送邮件',exact:true});await expect(dialog).toBeVisible();const box=await dialog.boundingBox();expect(box.x).toBeGreaterThanOrEqual(0);expect(box.x+box.width).toBeLessThanOrEqual(391);expect(box.y+box.height).toBeLessThanOrEqual(665);
 for(let i=0;i<12;i++){await page.keyboard.press('Tab');expect(await dialog.evaluate(el=>el.contains(document.activeElement))).toBe(true);}expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1)).toBe(true);
});
test('slow sender lookup never blocks opening or editing and reopening reuses loaded addresses',async({page})=>{
 let release,calls=0;await setup(page);await page.route('**/api/login/google/senders',async r=>{calls++;await new Promise(resolve=>release=resolve);await r.fulfill({json:{items:[{email:'sender@example.org',primary:true,defaultSender:true}],requiresAuthorization:false}});});
 await page.getByRole('button',{name:'发送邮件',exact:true}).click();await expect(page.getByRole('dialog',{name:'发送邮件',exact:true})).toBeVisible();await expect(page.getByLabel('邮件发件地址')).toBeEnabled();await page.getByLabel('邮件收件人',{exact:true}).fill('recipient@example.org');await expect.poll(()=>Boolean(release)).toBe(true);release();await expect(page.getByText('正在加载代发地址，可先填写收件人和查看正文…')).toHaveCount(0);
 await page.keyboard.press('Escape');await page.getByRole('button',{name:'发送邮件',exact:true}).click();await expect(page.getByLabel('邮件收件人',{exact:true})).toHaveValue('recipient@example.org');expect(calls).toBe(1);
 await page.getByRole('button',{name:'刷新发件地址'}).click();await expect.poll(()=>calls).toBe(2);release();
});

test('secondary mail actions can be collapsed while send remains available',async({page})=>{
 await setup(page);
 await page.getByText('更多',{exact:true}).click();
 await expect(page.getByRole('button',{name:'保存邮件并打开 Gmail'})).not.toBeVisible();
 await expect(page.getByRole('button',{name:'发送邮件',exact:true})).toBeVisible();
});

test('mail and menu actions share explicit primary and ghost button intents',async({page})=>{
 await setup(page);
 const send=page.getByRole('button',{name:'发送邮件',exact:true});
 await expect(send).toHaveAttribute('data-ui-intent','primary');
 await expect(send).toHaveClass(/rt-high-contrast/);
 await expect(page.getByRole('button',{name:'保存邮件并打开 Gmail'})).toHaveAttribute('data-ui-intent','ghost');
 await expect(page.getByRole('link',{name:'邮箱与发送设置'})).toHaveAttribute('data-ui-intent','ghost');
 await send.click();const dialog=page.getByRole('dialog',{name:'发送邮件'});
 await expect(dialog.getByRole('button',{name:'关闭发送邮件'})).toHaveAttribute('data-ui-intent','ghost');
 await expect(dialog.getByRole('button',{name:'预览并确认邮件'})).toHaveAttribute('data-ui-intent','primary');
});
