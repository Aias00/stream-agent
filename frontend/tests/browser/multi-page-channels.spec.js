import {test,expect} from '@playwright/test';
import {spawn} from 'node:child_process';
import {mkdtempSync,openSync,closeSync} from 'node:fs';
import {tmpdir} from 'node:os';import {join} from 'node:path';import net from 'node:net';import http from 'node:http';import {createHmac} from 'node:crypto';
let server,upstream,origin;const secret='multi-page-browser-secret-at-least-32-bytes';
function token(){const a=Buffer.from(JSON.stringify({alg:'HS256',typ:'JWT'})).toString('base64url'),b=Buffer.from(JSON.stringify({iss:'multi-page',aud:'stream-agent',sub:'alice',tenant_id:'multi-page',scope:'runs:read runs:execute runs:cancel',exp:Math.floor(Date.now()/1000)+3600})).toString('base64url');return `${a}.${b}.${createHmac('sha256',secret).update(a+'.'+b).digest('base64url')}`;}
async function port(){const s=net.createServer();await new Promise(r=>s.listen(0,'127.0.0.1',r));const p=s.address().port;await new Promise(r=>s.close(r));return p;}
test.beforeAll(async()=>{
 upstream=http.createServer((req,res)=>{let body='';req.on('data',x=>body+=x);req.on('end',()=>{const input=JSON.parse(body).messages.filter(x=>x.role==='user').at(-1)?.content||'';res.writeHead(200,{'Content-Type':'text/event-stream'});res.end('data: '+JSON.stringify({choices:[{delta:{content:'回复：'+input}}]})+'\n\ndata: [DONE]\n\n');});});await new Promise(r=>upstream.listen(0,'127.0.0.1',r));
 const dir=mkdtempSync(join(tmpdir(),'stream-agent-pages-')),p=await port(),fd=openSync(join(dir,'server.log'),'a');origin=`http://127.0.0.1:${p}`;
 server=spawn(join(process.env.JAVA_HOME,'bin/java'),['-jar',process.env.AGENT_TEST_JAR||'target/stream-agent-0.1.0-SNAPSHOT.jar',`--server.port=${p}`,'--agent.grpc.port=0','--agent.models.mode=compatible',`--agent.models.base-url=http://127.0.0.1:${upstream.address().port}/v1`,'--agent.models.chat-model=fixture','--agent.models.tts-enabled=false','--agent.kafka.enabled=false','--agent.redis.enabled=false','--agent.auth.enabled=true','--agent.account.channels.enabled=true',`--agent.auth.jwt-secret=${secret}`,'--agent.auth.issuer=multi-page','--agent.auth.audience=stream-agent',`--spring.datasource.url=jdbc:h2:file:${join(dir,'db')};MODE=MySQL;DB_CLOSE_ON_EXIT=FALSE;MAX_COMPACT_TIME=60000`],{stdio:['ignore',fd,fd]});closeSync(fd);
 await expect.poll(async()=>{try{return(await fetch(origin+'/api/config')).status;}catch{return 0;}},{timeout:30000}).toBe(200);
});
test.afterAll(async()=>{server?.kill();upstream?.closeAllConnections();await new Promise(r=>upstream.close(r));});
async function login(page){await page.goto(origin);await page.locator('#identity-token').fill(token());await page.locator('#identity-login button[type=submit]').click();await expect(page.locator('#status')).toContainText('已连接');await expect(page.locator('#identity-login')).toBeHidden();}
async function submit(page,text){await page.locator('#text').fill(text);await page.locator('#send').click();}
async function completed(page,count){await expect(page.locator('[data-run-id]')).toHaveCount(count);await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','COMPLETED');}
async function state(page){return page.evaluate(async()=>{const names=(await indexedDB.databases()).map(x=>x.name),base=names.find(x=>x.startsWith('stream-agent-account-')&&!x.includes(':page:')),id=sessionStorage.getItem('stream-agent-page:'+base);const req=indexedDB.open(id?base+':page:'+id:base);const db=await new Promise((r,j)=>{req.onsuccess=()=>r(req.result);req.onerror=()=>j(req.error);});return new Promise((r,j)=>{const tx=db.transaction('state'),s=tx.objectStore('state').get('session'),d=tx.objectStore('state').get('channel-device-id');tx.oncomplete=()=>{db.close();r({session:s.result,device:d.result,name:db.name});};tx.onabort=()=>j(tx.error);});});}
for(const noLocks of [false,true])test(`same-account pages can send and follow the same conversation (${noLocks?'IndexedDB leases':'Web Locks'})`,async({browser})=>{
 const context=await browser.newContext();if(noLocks)await context.addInitScript(()=>Object.defineProperty(navigator,'locks',{value:undefined,configurable:true}));
 try{
  const a=await context.newPage();await login(a);await submit(a,'共享历史');await completed(a,1);
  const b=await context.newPage();await login(b);await completed(b,1);
  const beforeA=await state(a),beforeB=await state(b);expect(beforeB.session.credentials.session_id).toBe(beforeA.session.credentials.session_id);expect(beforeB.device).not.toBe(beforeA.device);expect(beforeB.name).not.toBe(beforeA.name);
  await a.locator('#text').fill('A 独立草稿');await submit(b,'B 页面发送');await completed(a,2);await completed(b,2);await expect(a.locator('#text')).toHaveValue('A 独立草稿');
  await b.reload();await b.locator('#identity-token').fill(token());await b.locator('#identity-login button[type=submit]').click();await expect(b.locator('#status')).toContainText('已连接');await completed(b,2);expect((await state(b)).device).toBe(beforeB.device);
  await submit(a,'A 页面发送');await completed(a,3);await completed(b,3);
  await a.locator('#text').fill('并发 A');await b.locator('#text').fill('并发 B');await Promise.all([a.locator('#send').click(),b.locator('#send').click()]);await completed(a,5);await completed(b,5);
  const history=await a.request.get(origin+'/api/account/conversations/'+beforeA.session.credentials.session_id+'/history',{headers:{Authorization:'Bearer '+token()}});const rows=(await history.json()).runs;for(const input of ['并发 A','并发 B'])expect(rows.filter(r=>r.input_text===input)).toHaveLength(1);
  await b.locator('#new-conversation').click();await expect(b.locator('[data-run-id]')).toHaveCount(0);await expect(b.locator('#status')).toContainText('已连接');await submit(b,'独立新会话');await completed(b,1);await expect(a.locator('[data-run-id]')).toHaveCount(5);expect((await state(b)).session.credentials.session_id).not.toBe(beforeA.session.credentials.session_id);
  await expect(a.locator('#log')).not.toContainText('只保留一个写入');await expect(b.locator('#log')).not.toContainText('只保留一个写入');
 }finally{await context.close();}
});
test('closing a secondary page preserves its pending command for the next page',async({browser})=>{
 const context=await browser.newContext();try{
  const a=await context.newPage();await login(a);await submit(a,'恢复前历史');await completed(a,1);
  const b=await context.newPage();await login(b);await completed(b,1);
  await b.route('**/channels/*/devices/*/commands',r=>r.abort());await submit(b,'待发消息只执行一次');
  await expect.poll(async()=>(await state(b)).session.pending.length).toBe(1);const before=await state(b),command=before.session.pending[0].command_id;await b.close();
  const c=await context.newPage();await login(c);await completed(c,2);await completed(a,2);const after=await state(c);
  expect(after.device).toBe(before.device);expect(after.name).toBe(before.name);expect(after.session.pending).toHaveLength(0);await expect(a.locator('#log')).toContainText('回复：待发消息只执行一次');
  const reply=await c.request.get(origin+'/api/account/conversations/'+after.session.credentials.session_id+'/history',{headers:{Authorization:'Bearer '+token()}});expect(reply.ok()).toBe(true);const data=await reply.json();expect(data.runs.filter(r=>r.input_text==='待发消息只执行一次')).toHaveLength(1);expect(command).toBeTruthy();
 }finally{await context.close();}
});

test('a duplicated tab cannot reuse the live page outbox or device',async({browser})=>{
 const context=await browser.newContext();try{
  const a=await context.newPage();await login(a);await submit(a,'复制标签前历史');await completed(a,1);
  const b=await context.newPage();await login(b);await completed(b,1);const before=await state(b);await b.locator('#text').fill('B 的草稿');
  const saved=await b.evaluate(()=>Object.fromEntries(Object.entries(sessionStorage)));const c=await context.newPage();await c.addInitScript(values=>{for(const [key,value] of Object.entries(values))sessionStorage.setItem(key,value);},saved);await login(c);await completed(c,1);
  expect((await state(c)).device).not.toBe(before.device);expect((await state(c)).name).not.toBe(before.name);await submit(c,'复制页面发送');await completed(a,2);await completed(b,2);await completed(c,2);await expect(b.locator('#text')).toHaveValue('B 的草稿');
 }finally{await context.close();}
});
