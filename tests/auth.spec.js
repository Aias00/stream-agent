import {test,expect} from '@playwright/test';
import {spawn} from 'node:child_process';
import {mkdtempSync,openSync,closeSync,existsSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {once} from 'node:events';
import {createHmac,createHash} from 'node:crypto';
import net from 'node:net';

let server,origin;
const secret='browser-test-secret-at-least-32-bytes';
const java=process.env.JAVA_HOME?join(process.env.JAVA_HOME,'bin/java'):existsSync('/opt/homebrew/opt/openjdk@21/bin/java')?'/opt/homebrew/opt/openjdk@21/bin/java':'java';
function token(user='alice',scope='runs:read runs:execute'){
  const header=Buffer.from(JSON.stringify({alg:'HS256',typ:'JWT'})).toString('base64url');
  const claims=Buffer.from(JSON.stringify({iss:'browser-test',aud:'stream-agent',sub:user,tenant_id:'tenant-browser',scope,exp:Math.floor(Date.now()/1000)+120})).toString('base64url');
  return `${header}.${claims}.${createHmac('sha256',secret).update(`${header}.${claims}`).digest('base64url')}`;
}
test.beforeAll(async()=>{
  const directory=mkdtempSync(join(tmpdir(),'stream-agent-auth-browser-'));
  const socket=net.createServer();await new Promise(resolve=>socket.listen(0,'127.0.0.1',resolve));const port=socket.address().port;await new Promise(resolve=>socket.close(resolve));origin=`http://127.0.0.1:${port}`;
  const fd=openSync(join(directory,'server.log'),'a');
  server=spawn(java,['-jar',(process.env.AGENT_TEST_JAR || 'target/stream-agent-0.1.0-SNAPSHOT.jar'),`--server.port=${port}`,'--agent.grpc.port=0','--agent.auth.enabled=true',`--agent.auth.jwt-secret=${secret}`,'--agent.auth.issuer=browser-test','--agent.auth.audience=stream-agent',`--spring.datasource.url=jdbc:h2:file:${join(directory,'database')};MODE=MySQL;WRITE_DELAY=0;MAX_COMPACT_TIME=60000;DB_CLOSE_ON_EXIT=FALSE`],{stdio:['ignore',fd,fd]});closeSync(fd);
  await expect.poll(async()=>{try{return (await fetch(origin+'/api/config')).status;}catch{return 0;}},{timeout:25000}).toBe(200);
});
test.beforeEach(async({page})=>{await page.addInitScript(name=>window.__accountTestDB=name,'stream-agent-account-'+createHash('sha256').update('tenant-browser\0alice').digest('hex'));});
test.afterAll(async()=>{if(server && server.exitCode===null){const exit=once(server,'exit');server.kill('SIGTERM');await exit;}});

test('authenticated session login resumes after refresh without persisting the identity JWT',async({page})=>{
  const jwt=token();await page.goto(origin);await expect(page.locator('#identity-login')).toBeVisible();
  await page.locator('#identity-token').fill(jwt);await page.locator('#identity-login button[type="submit"]').click();
  await expect(page.locator('#status')).toContainText('已连接');await expect(page.locator('#identity-login')).toBeHidden();
  await page.locator('#text').fill('authenticated text');await page.locator('#send').click();await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','COMPLETED');
  const stored=await page.evaluate(()=>new Promise((resolve,reject)=>{const r=indexedDB.open(window.__accountTestDB,2);r.onsuccess=()=>{const read=r.result.transaction('state').objectStore('state').get('session');read.onsuccess=()=>{resolve(JSON.stringify(read.result));r.result.close();};read.onerror=reject;};r.onerror=reject;}));
  expect(stored).not.toContain(jwt);expect(stored).toContain('resume_token');
  await page.reload();await expect(page.locator('#identity-login')).toBeVisible();await expect(page.locator('#log')).toHaveCount(0);await page.locator('#identity-token').fill(jwt);await page.locator('#identity-login button[type=submit]').click();await expect(page.locator('#status')).toContainText('已连接');await expect(page.locator('#identity-login')).toBeHidden();await expect(page.locator('#log')).toContainText('authenticated text');expect(await page.locator('[data-run-id]').count()).toBe(1);
});


test('reauthentication preserves the pending command and rejects switching users',async({page})=>{
  let hold=true,needsRefresh=false,acceptRefresh=false,creates=0,currentSocket;
  page.on('request',request=>{if(request.method()==='POST' && request.url()===origin+'/api/sessions')creates++;});
  await page.routeWebSocket('**/ws',route=>{
    currentSocket=route;const server=route.connectToServer();
    route.onMessage(message=>{if(typeof message==='string' && hold && JSON.parse(message).type==='text.submit')return;server.send(message);});
  });
  await page.route(/\/api\/sessions\/[^/]+$/,async route=>{
    if(route.request().method()==='GET' && needsRefresh){await route.fulfill({status:401,contentType:'application/json',body:'{}'});return;}
    await route.continue();
  });
  await page.route('**/api/sessions/*/identity',async route=>{
    if(needsRefresh && !acceptRefresh)return route.fulfill({status:401,contentType:'application/json',body:'{}'});
    const response=await route.fetch();if(response.ok())needsRefresh=false;await route.fulfill({response});
  });
  await page.route('**/api/account/conversations/*/history',async route=>{
    if(needsRefresh && !acceptRefresh)return route.fulfill({status:401,contentType:'application/json',body:'{}'});
    await route.continue();
  });
  await page.goto(origin);await page.locator('#identity-token').fill(token());await page.locator('#identity-login button[type="submit"]').click();
  await expect(page.locator('#status')).toContainText('已连接');
  await page.locator('#text').fill('queued before reauthentication');await page.locator('#send').click();
  await expect(page.locator('#pending')).toContainText('本地未确认命令 1');
  needsRefresh=true;await currentSocket.close({code:1001,reason:'fixture requires same-owner refresh'});await expect(page.locator('#identity-login')).toBeVisible();
  await page.locator('#identity-token').fill(token('bob'));await page.locator('#identity-login button[type="submit"]').click();
  await expect(page.locator('#reconnect-session')).toBeVisible();await expect(page.locator('#pending')).toContainText('本地未确认命令 1');
  await page.locator('#reconnect-session').click();await expect(page.locator('#identity-login')).toBeVisible();
  hold=false;acceptRefresh=true;const jwt=token();await page.locator('#identity-token').fill(jwt);await page.locator('#identity-login button[type="submit"]').click();
  await expect(page.locator('#status')).toContainText('已连接');await expect(page.locator('#pending')).toContainText('本地未确认命令 0');
  await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','COMPLETED');expect(await page.locator('[data-run-id]').count()).toBe(1);expect(creates).toBe(1);
  const stored=await page.evaluate(()=>new Promise(resolve=>{const r=indexedDB.open(window.__accountTestDB,2);r.onsuccess=()=>{const read=r.result.transaction('state').objectStore('state').get('session');read.onsuccess=()=>{resolve(JSON.stringify(read.result));r.result.close();};};}));expect(stored).not.toContain(jwt);
});

test('temporary identity-check network failure retries without another login',async({page})=>{
  await page.goto(origin);await page.locator('#identity-token').fill(token());await page.locator('#identity-login button[type="submit"]').click();await expect(page.locator('#status')).toContainText('已连接');
  let failures=0;
  await page.route(/\/api\/sessions\/[^/]+$/,async route=>{
    if(route.request().method()==='GET' && failures<2){failures++;await route.abort('failed');return;}
    await route.continue();
  });
  await page.reload();await expect(page.locator('#identity-login')).toBeVisible();await page.locator('#identity-token').fill(token());await page.locator('#identity-login button[type=submit]').click();await expect(page.locator('#status')).toContainText('已连接',{timeout:15000});expect(failures).toBe(2);await expect(page.locator('#identity-login')).toBeHidden();
  await page.locator('#text').fill('recovered authenticated connection');await page.locator('#send').click();await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','COMPLETED');
});

test('identity close renews the current proof across a 503 without losing the pending command',async({page})=>{
  let hold=true,currentSocket,renewals=0,creates=0;
  page.on('request',request=>{if(request.method()==='POST' && request.url()===origin+'/api/sessions')creates++;});
  await page.routeWebSocket('**/ws',route=>{currentSocket=route;const server=route.connectToServer();route.onMessage(message=>{if(typeof message==='string' && hold && JSON.parse(message).type==='text.submit')return;server.send(message);});});
  await page.goto(origin);await page.locator('#identity-token').fill(token());await page.locator('#identity-login button[type="submit"]').click();await expect(page.locator('#status')).toContainText('已连接');
  await page.locator('#text').fill('pending during identity close');await page.locator('#send').click();await expect(page.locator('#pending')).toContainText('本地未确认命令 1');
  await page.route('**/api/sessions/*/identity',async route=>{renewals++;if(renewals===1)return route.fulfill({status:503,contentType:'application/json',body:'{}'});hold=false;await route.continue();});
  await currentSocket.close({code:4401,reason:'fixture current proof needs verification'});
  await expect.poll(()=>renewals,{timeout:15000}).toBeGreaterThanOrEqual(2);await expect(page.locator('#identity-login')).toBeHidden();await expect(page.locator('#status')).toContainText('已连接');await expect(page.locator('#pending')).toContainText('本地未确认命令 0');await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','COMPLETED');expect(await page.locator('[data-run-id]').count()).toBe(1);expect(creates).toBe(1);
});

async function clientState(page){
  return page.evaluate(()=>new Promise((resolve,reject)=>{const request=indexedDB.open(window.__accountTestDB,2);request.onsuccess=()=>{const db=request.result,read=db.transaction('state').objectStore('state').get('session');read.onsuccess=()=>{resolve(read.result);db.close();};read.onerror=()=>reject(read.error);};request.onerror=()=>reject(request.error);}));
}
async function seedPending(page,pending){
  const created=await fetch(origin+'/api/sessions',{method:'POST',headers:{'Content-Type':'application/json',Authorization:'Bearer '+token()},body:JSON.stringify({client_stream_id:crypto.randomUUID()})});
  expect(created.status).toBe(200);const credentials=await created.json();
  // Seed the same Origin without booting the application or relying on a bundle filename.
  await page.goto(origin+'/api/config');
  await page.evaluate(async({credentials,pending})=>{
    const db=await new Promise((resolve,reject)=>{const request=indexedDB.open(window.__accountTestDB,2);request.onupgradeneeded=()=>{request.result.createObjectStore('state');request.result.createObjectStore('audio');};request.onsuccess=()=>resolve(request.result);request.onerror=()=>reject(request.error);});
    await new Promise((resolve,reject)=>{const tx=db.transaction('state','readwrite');tx.objectStore('state').put({credentials,pending,next_seq:pending.length+1,cursor:0,runs:[],audio_pending:[],played:{},discarded:{}},'session');tx.oncomplete=resolve;tx.onerror=()=>reject(tx.error);});db.close();
  },{credentials,pending});
  await page.goto(origin);await page.locator('#identity-token').fill(token());await page.locator('#identity-login button[type=submit]').click();return credentials;
}

test('whitespace consumes no sequence and execute-only users can submit again during generation',async({page})=>{
  const commands=[];
  await page.routeWebSocket('**/ws',route=>{const server=route.connectToServer();route.onMessage(message=>{if(typeof message==='string'){const event=JSON.parse(message);if(event.command_id)commands.push(event);}server.send(message);});});
  await page.goto(origin);await page.locator('#identity-token').fill(token());await page.locator('#identity-login button[type="submit"]').click();await expect(page.locator('#status')).toContainText('已连接');
  await page.locator('#text').fill('   ');await page.locator('#send').click();await expect(page.locator('#log')).toContainText('请输入非空白文字');
  expect((await clientState(page)).next_seq).toBe(1);expect((await clientState(page)).pending).toEqual([]);expect(commands).toEqual([]);
  await page.locator('#text').fill('first generation '+ 'stream '.repeat(100));await page.locator('#send').click();await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','RUNNING');
  await page.locator('#text').fill('second prompt with execute permission');await page.locator('#send').click();
  await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','COMPLETED');await expect(page.locator('#pending')).toContainText('本地未确认命令 0');
  expect(commands.map(command=>[command.type,command.client_seq])).toEqual([['text.submit',1],['text.submit',2]]);
  expect(commands.every(command=>!('delivery' in command))).toBe(true);expect((await clientState(page)).next_seq).toBe(3);
});

test('an explicit stop denied by permissions retries the same command after same-owner login refresh',async({page})=>{
  const interrupts=[];
  await page.routeWebSocket('**/ws',route=>{const server=route.connectToServer();route.onMessage(message=>{if(typeof message==='string' && JSON.parse(message).type==='interrupt')interrupts.push(JSON.parse(message));server.send(message);});});
  await page.goto(origin);await page.locator('#identity-token').fill(token());await page.locator('#identity-login button[type="submit"]').click();await expect(page.locator('#status')).toContainText('已连接');
  await page.locator('#text').fill('running while permission changes '+ 'generation '.repeat(150));await page.locator('#send').click();await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','RUNNING');
  await page.locator('#stop').click();await expect(page.locator('#rejected-command')).toBeVisible();await expect(page.locator('#rejection-message')).toContainText('当前权限不足');
  const rejected=(await clientState(page)).pending[0];expect(rejected.type).toBe('interrupt');expect(rejected.client_seq).toBe(2);
  await page.locator('#refresh-identity').click();await expect(page.locator('#identity-login')).toBeVisible();
  await page.locator('#identity-token').fill(token('alice','runs:read runs:execute runs:cancel'));await page.locator('#identity-login button[type="submit"]').click();
  await expect(page.locator('#pending')).toContainText('本地未确认命令 0');await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','CANCELLED');
  expect(interrupts).toHaveLength(2);expect(interrupts.map(command=>[command.command_id,command.client_seq])).toEqual([[rejected.command_id,2],[rejected.command_id,2]]);
  expect((await clientState(page)).next_seq).toBe(3);
  await page.locator('#text').fill('message after permission recovery');await page.locator('#send').click();await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','COMPLETED');
});

test('discarding a proven rejected command preserves later messages and moves only never-sent sequences',async({page})=>{
  const pending=[{type:'text.submit',text:'   ',command_id:crypto.randomUUID(),client_seq:1,delivery:'sent'},{type:'text.submit',text:'later queued one',command_id:crypto.randomUUID(),client_seq:2,delivery:'never_sent'},{type:'text.submit',text:'later queued two',command_id:crypto.randomUUID(),client_seq:3,delivery:'never_sent'}];
  const sent=[];
  await page.routeWebSocket('**/ws',route=>{const server=route.connectToServer();route.onMessage(message=>{if(typeof message==='string' && JSON.parse(message).command_id)sent.push(JSON.parse(message));server.send(message);});});
  const credentials=await seedPending(page,pending);await expect(page.locator('#rejected-command')).toBeVisible();
  await expect.poll(async()=>(await clientState(page)).rejection?.command_id).toBe(pending[0].command_id);await expect(page.locator('#discard-rejected')).toBeEnabled();
  expect((await clientState(page)).rejection.not_accepted).toBe(true);await page.locator('#discard-rejected').click();
  await expect(page.locator('#pending')).toContainText('本地未确认命令 0');await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','COMPLETED');
  const state=await clientState(page);expect(state.next_seq).toBe(3);expect(state.rejected_history[0].command_id).toBe(pending[0].command_id);expect(state.rejected_history[0].action).toBe('discarded');
  expect(sent.map(command=>[command.command_id,command.client_seq])).toEqual([[pending[0].command_id,1],[pending[1].command_id,1],[pending[2].command_id,2]]);
  const snapshot=await page.evaluate(async c=>(await fetch('/api/sessions/'+c.session_id,{headers:{Authorization:'Bearer '+c.resume_token,'X-Client-Stream':c.client_stream_id,'X-Identity-Token':'Bearer '+c.jwt}})).json(),{...credentials,jwt:token()});
  expect(snapshot.expected_client_seq).toBe(3);expect(snapshot.runs).toHaveLength(2);
});

test('correction creates a new command but never renumbers later commands with unknown delivery',async({page})=>{
  const pending=[{type:'text.submit',text:'   ',command_id:crypto.randomUUID(),client_seq:1,delivery:'sent'},{type:'text.submit',text:'preserve unknown-delivery command',command_id:crypto.randomUUID(),client_seq:2}];
  const sent=[];
  await page.routeWebSocket('**/ws',route=>{const server=route.connectToServer();route.onMessage(message=>{if(typeof message==='string' && JSON.parse(message).command_id)sent.push(JSON.parse(message));server.send(message);});});
  await seedPending(page,pending);await expect(page.locator('#rejected-command')).toBeVisible();
  await expect.poll(async()=>(await clientState(page)).rejection?.command_id).toBe(pending[0].command_id);await expect(page.locator('#correct-rejected')).toBeEnabled();await expect(page.locator('#discard-rejected')).toBeDisabled();
  await page.locator('#rejected-text').fill('corrected valid input');await page.locator('#correct-rejected').click();
  await expect(page.locator('#pending')).toContainText('本地未确认命令 0');await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','COMPLETED');
  const state=await clientState(page),record=state.rejected_history[0];expect(record.command_id).toBe(pending[0].command_id);expect(record.action).toBe('corrected');expect(record.replacement_id).not.toBe(pending[0].command_id);
  expect(sent.map(command=>[command.command_id,command.client_seq])).toEqual([[pending[0].command_id,1],[record.replacement_id,1],[pending[1].command_id,2]]);expect(state.next_seq).toBe(3);
});

test('unknown ACKs and old-epoch NACKs cannot alter the queue and quota retry preserves identity',async({page})=>{
  const pending=[{type:'text.submit',text:'quota-paused first message',command_id:crypto.randomUUID(),client_seq:1,delivery:'never_sent'},{type:'text.submit',text:'preserved second message',command_id:crypto.randomUUID(),client_seq:2,delivery:'never_sent'}];
  let epoch,waiting,released=false;const sent=[];
  await page.routeWebSocket('**/ws',route=>{
    const server=route.connectToServer();
    server.onMessage(message=>{if(typeof message==='string' && JSON.parse(message).type==='session.ready')epoch=JSON.parse(message).connection_epoch;route.send(message);});
    route.onMessage(message=>{
      if(typeof message==='string'){
        const event=JSON.parse(message);
        if(event.type==='text.submit'){
          sent.push(event);
          if(!released){waiting={route,event};route.send(JSON.stringify({type:'command.ack',command_id:pending[1].command_id,connection_epoch:epoch,expected_client_seq:3}));route.send(JSON.stringify({type:'command.nack',text:'empty_input',command_id:event.command_id,connection_epoch:epoch-1,expected_client_seq:1,state:{not_accepted:true}}));return;}
        }
      }server.send(message);
    });
  });
  await seedPending(page,pending);await expect.poll(()=>Boolean(waiting)).toBe(true);
  await page.waitForTimeout(200);expect((await clientState(page)).pending.map(command=>[command.command_id,command.client_seq])).toEqual(pending.map(command=>[command.command_id,command.client_seq]));await expect(page.locator('#rejected-command')).toBeHidden();
  waiting.route.send(JSON.stringify({type:'command.nack',text:'tenant_quota_exceeded',command_id:waiting.event.command_id,connection_epoch:epoch,expected_client_seq:1,state:{not_accepted:true}}));
  await expect(page.locator('#rejected-command')).toBeVisible();await expect(page.locator('#rejection-message')).toContainText('当前配额不足');released=true;await page.locator('#retry-pending').click();
  await expect(page.locator('#pending')).toContainText('本地未确认命令 0');await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','COMPLETED');
  expect(sent.map(command=>[command.command_id,command.client_seq])).toEqual([[pending[0].command_id,1],[pending[0].command_id,1],[pending[1].command_id,2]]);expect((await clientState(page)).rejected_history).toEqual([]);
});
