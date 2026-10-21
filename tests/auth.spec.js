import {test,expect} from '@playwright/test';
import {spawn} from 'node:child_process';
import {mkdtempSync,openSync,closeSync,existsSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {once} from 'node:events';
import {createHmac} from 'node:crypto';
import net from 'node:net';

let server,origin;
const secret='browser-test-secret-at-least-32-bytes';
const java=process.env.JAVA_HOME?join(process.env.JAVA_HOME,'bin/java'):existsSync('/opt/homebrew/opt/openjdk@21/bin/java')?'/opt/homebrew/opt/openjdk@21/bin/java':'java';
function token(user='alice'){
  const header=Buffer.from(JSON.stringify({alg:'HS256',typ:'JWT'})).toString('base64url');
  const claims=Buffer.from(JSON.stringify({iss:'browser-test',aud:'stream-agent',sub:user,tenant_id:'tenant-browser',scope:'runs:read runs:execute',exp:Math.floor(Date.now()/1000)+120})).toString('base64url');
  return `${header}.${claims}.${createHmac('sha256',secret).update(`${header}.${claims}`).digest('base64url')}`;
}
test.beforeAll(async()=>{
  const directory=mkdtempSync(join(tmpdir(),'stream-agent-auth-browser-'));
  const socket=net.createServer();await new Promise(resolve=>socket.listen(0,'127.0.0.1',resolve));const port=socket.address().port;await new Promise(resolve=>socket.close(resolve));origin=`http://127.0.0.1:${port}`;
  const fd=openSync(join(directory,'server.log'),'a');
  server=spawn(java,['-jar','target/stream-agent-0.1.0-SNAPSHOT.jar',`--server.port=${port}`,'--agent.grpc.port=0','--agent.auth.enabled=true',`--agent.auth.jwt-secret=${secret}`,'--agent.auth.issuer=browser-test','--agent.auth.audience=stream-agent',`--spring.datasource.url=jdbc:h2:file:${join(directory,'database')};MODE=MySQL;WRITE_DELAY=0;DB_CLOSE_ON_EXIT=FALSE`],{stdio:['ignore',fd,fd]});closeSync(fd);
  await expect.poll(async()=>{try{return (await fetch(origin+'/api/config')).status;}catch{return 0;}},{timeout:25000}).toBe(200);
});
test.afterAll(async()=>{if(server && server.exitCode===null){const exit=once(server,'exit');server.kill('SIGTERM');await exit;}});

test('authenticated session login resumes after refresh without persisting the identity JWT',async({page})=>{
  const jwt=token();await page.goto(origin);await expect(page.locator('#identity-login')).toBeVisible();
  await page.locator('#identity-token').fill(jwt);await page.locator('#identity-login button').click();
  await expect(page.locator('#status')).toContainText('已连接');await expect(page.locator('#identity-login')).toBeHidden();
  await page.locator('#text').fill('authenticated text');await page.locator('#chat button').click();await expect(page.locator('#log')).toContainText('COMPLETED');
  const stored=await page.evaluate(()=>new Promise((resolve,reject)=>{const r=indexedDB.open('stream-agent-v2',2);r.onsuccess=()=>{const read=r.result.transaction('state').objectStore('state').get('session');read.onsuccess=()=>{resolve(JSON.stringify(read.result));r.result.close();};read.onerror=reject;};r.onerror=reject;}));
  expect(stored).not.toContain(jwt);expect(stored).toContain('resume_token');
  await page.reload();await expect(page.locator('#status')).toContainText('已连接');await expect(page.locator('#identity-login')).toBeHidden();await expect(page.locator('#log')).toContainText('authenticated text');expect(await page.locator('#log > div').count()).toBe(1);
});


test('reauthentication preserves the pending command and rejects switching users',async({page})=>{
  let hold=true,needsRefresh=false,creates=0;
  page.on('request',request=>{if(request.method()==='POST' && request.url()===origin+'/api/sessions')creates++;});
  await page.routeWebSocket('**/ws',route=>{
    const server=route.connectToServer();
    route.onMessage(message=>{if(typeof message==='string' && hold && JSON.parse(message).type==='text.submit')return;server.send(message);});
  });
  await page.route(/\/api\/sessions\/[^/]+$/,async route=>{
    if(route.request().method()==='GET' && needsRefresh){await route.fulfill({status:401,contentType:'application/json',body:'{}'});return;}
    await route.continue();
  });
  await page.route('**/api/sessions/*/identity',async route=>{
    const response=await route.fetch();if(response.ok())needsRefresh=false;await route.fulfill({response});
  });
  await page.goto(origin);await page.locator('#identity-token').fill(token());await page.locator('#identity-login button').click();
  await expect(page.locator('#status')).toContainText('已连接');
  await page.locator('#text').fill('queued before reauthentication');await page.locator('#chat button').click();
  await expect(page.locator('#pending')).toContainText('本地未确认命令 1');
  needsRefresh=true;await page.reload();await expect(page.locator('#identity-login')).toBeVisible();
  await page.locator('#identity-token').fill(token('bob'));await page.locator('#identity-login button').click();
  await expect(page.locator('#reconnect-session')).toBeVisible();await expect(page.locator('#pending')).toContainText('本地未确认命令 1');
  await page.locator('#reconnect-session').click();await expect(page.locator('#identity-login')).toBeVisible();
  hold=false;const jwt=token();await page.locator('#identity-token').fill(jwt);await page.locator('#identity-login button').click();
  await expect(page.locator('#status')).toContainText('已连接');await expect(page.locator('#pending')).toContainText('本地未确认命令 0');
  await expect(page.locator('#log')).toContainText('COMPLETED');expect(await page.locator('#log > div').count()).toBe(1);expect(creates).toBe(1);
  const stored=await page.evaluate(()=>new Promise(resolve=>{const r=indexedDB.open('stream-agent-v2',2);r.onsuccess=()=>{const read=r.result.transaction('state').objectStore('state').get('session');read.onsuccess=()=>{resolve(JSON.stringify(read.result));r.result.close();};};}));expect(stored).not.toContain(jwt);
});

test('temporary identity-check network failure retries without another login',async({page})=>{
  await page.goto(origin);await page.locator('#identity-token').fill(token());await page.locator('#identity-login button').click();await expect(page.locator('#status')).toContainText('已连接');
  let failures=0;
  await page.route(/\/api\/sessions\/[^/]+$/,async route=>{
    if(route.request().method()==='GET' && failures<2){failures++;await route.abort('failed');return;}
    await route.continue();
  });
  await page.reload();await expect(page.locator('#status')).toContainText('已连接',{timeout:15000});expect(failures).toBe(2);await expect(page.locator('#identity-login')).toBeHidden();
  await page.locator('#text').fill('recovered authenticated connection');await page.locator('#chat button').click();await expect(page.locator('#log')).toContainText('COMPLETED');
});
