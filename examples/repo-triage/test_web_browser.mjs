import test from 'node:test';
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {createInterface} from 'node:readline';
import {fileURLToPath} from 'node:url';
import {chromium,expect} from '@playwright/test';

async function fixture(run){
 const child=spawn('python3',[fileURLToPath(new URL('./test_web.py',import.meta.url)),'--serve-fixture'],{stdio:['ignore','pipe','ignore']});
 let browser;
 try{
  const lines=createInterface({input:child.stdout});
  const config=await new Promise((resolve,reject)=>{const timer=setTimeout(()=>reject(Error('Fixture startup timeout')),10000);lines.once('line',line=>{clearTimeout(timer);resolve(JSON.parse(line));});child.once('exit',()=>{clearTimeout(timer);reject(Error('Fixture exited'));});});
  browser=await chromium.launch({headless:true});const page=await browser.newPage();const errors=[];page.on('pageerror',error=>errors.push(error.name));
  await page.goto(config.origin+'/reviews/');await expect(page.locator('#login')).toBeVisible();
  await run(page,config);assert.deepEqual(errors,[]);
 }finally{await browser?.close();child.kill('SIGTERM');}
}

test('independent login, repository selection, safe text, usage refresh and logout',()=>fixture(async(page,config)=>{
 await page.locator('#access-key').fill('wrong');await page.getByRole('button',{name:'进入审阅工作台 →'}).click();await expect(page.locator('#login-error')).toContainText('业务访问密钥不正确');
 await page.locator('#access-key').fill(config.key);await page.getByRole('button',{name:'进入审阅工作台 →'}).click();await expect(page.locator('#workspace')).toBeVisible();
 await expect(page.locator('.item')).toHaveCount(2);
 await page.getByRole('button').filter({hasText:'Review <img'}).click();
 await expect(page.locator('#detail')).toContainText('Validated fixture recommendation');
 await expect(page.locator('#detail')).toContainText('Patch changed');
 await expect(page.locator('#detail')).toContainText('尚未刷新用量');
 assert.equal(await page.locator('img').count(),0);assert.equal(await page.evaluate(()=>window.__injected),undefined);
 await page.getByRole('button',{name:'刷新本次用量'}).click();await expect(page.locator('#detail .usage-cell strong').first()).toHaveText('10');
 await expect(page.locator('#detail')).toContainText('完整用量 · 1 次模型调用');
 await expect(page.locator('#stream-status')).toContainText('执行已结束');
 await page.locator('#state').selectOption('ISSUE');await expect(page.locator('.item')).toHaveCount(1);
 await page.locator('#logout').click();await expect(page.locator('#login')).toBeVisible();await expect(page.locator('#items')).toBeEmpty();
}));

test('mobile console stays within viewport',()=>fixture(async(page,config)=>{
 await page.setViewportSize({width:390,height:844});await page.locator('#access-key').fill(config.key);await page.getByRole('button',{name:'进入审阅工作台 →'}).click();await expect(page.locator('.item')).toHaveCount(2);
 assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth<=window.innerWidth),true);
}));
