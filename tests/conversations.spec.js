import {test,expect,chromium} from '@playwright/test';
import {spawn} from 'node:child_process';
import {mkdtempSync,openSync,closeSync,existsSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {once} from 'node:events';
import {createHmac} from 'node:crypto';
import http from 'node:http';
import net from 'node:net';

const java=process.env.JAVA_HOME?join(process.env.JAVA_HOME,'bin/java'):existsSync('/opt/homebrew/opt/openjdk@21/bin/java')?'/opt/homebrew/opt/openjdk@21/bin/java':'java';
const secret='conversation-browser-secret-at-least-32-bytes';
let upstream,anonymous,authenticated,insecureBrowser;
const timers=new Set();

async function unusedPort(){const socket=net.createServer();await new Promise(resolve=>socket.listen(0,'127.0.0.1',resolve));const port=socket.address().port;await new Promise(resolve=>socket.close(resolve));return port;}
function token(user='alice'){
  const header=Buffer.from(JSON.stringify({alg:'HS256',typ:'JWT'})).toString('base64url');
  const claims=Buffer.from(JSON.stringify({iss:'conversation-browser',aud:'stream-agent',sub:user,tenant_id:'tenant-conversations',scope:'runs:read runs:execute runs:cancel',exp:Math.floor(Date.now()/1000)+180})).toString('base64url');
  return `${header}.${claims}.${createHmac('sha256',secret).update(`${header}.${claims}`).digest('base64url')}`;
}
async function startServer(auth=false){
  const directory=mkdtempSync(join(tmpdir(),'stream-agent-conversations-')),port=await unusedPort();
  const fd=openSync(join(directory,'server.log'),'a');
  const processHandle=spawn(java,['-jar','target/stream-agent-0.1.0-SNAPSHOT.jar',`--server.port=${port}`,'--agent.grpc.port=0','--agent.models.mode=compatible',`--agent.models.base-url=http://127.0.0.1:${upstream.address().port}/v1`,'--agent.models.chat-model=fixture','--agent.models.tts-enabled=false','--agent.kafka.enabled=false','--agent.redis.enabled=false',`--agent.auth.enabled=${auth}`,`--agent.auth.jwt-secret=${secret}`,'--agent.auth.issuer=conversation-browser','--agent.auth.audience=stream-agent',`--spring.datasource.url=jdbc:h2:file:${join(directory,'database')};MODE=MySQL;WRITE_DELAY=0;DB_CLOSE_ON_EXIT=FALSE`],{stdio:['ignore',fd,fd]});closeSync(fd);
  const origin=`http://127.0.0.1:${port}`;
  await expect.poll(async()=>{try{return(await fetch(origin+'/api/config')).status;}catch{return 0;}},{timeout:25000}).toBe(200);
  return {processHandle,origin,port};
}
async function stopServer(server){if(server?.processHandle.exitCode===null){const exited=once(server.processHandle,'exit');server.processHandle.kill('SIGKILL');await exited;}}
async function submit(page,text){await page.locator('#text').fill(text);await page.locator('#chat button').click();}
async function completed(page){await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','COMPLETED');}
function conversation(page,id){return page.locator(`button[data-conversation-id="${id}"]`);}
async function active(page){return (await stored(page,'session')).credentials.session_id;}
async function stored(page,key){
  return page.evaluate(key=>new Promise((resolve,reject)=>{
    const request=indexedDB.open('stream-agent-v2',2);request.onerror=()=>reject(request.error);
    request.onsuccess=()=>{const db=request.result,tx=db.transaction('state'),read=tx.objectStore('state').get(key);let result;read.onsuccess=()=>{result=read.result;};tx.oncomplete=()=>{db.close();resolve(result);};tx.onabort=()=>{db.close();reject(tx.error);};};
  }),key);
}
async function snapshot(page,state){
  return page.evaluate(async credentials=>(await fetch(`/api/sessions/${credentials.session_id}`,{headers:{Authorization:'Bearer '+credentials.resume_token,'X-Client-Stream':credentials.client_stream_id}})).json(),state.credentials);
}
async function createConversation(page){
  const previous=await active(page);await page.locator('#new-conversation').click();
  await expect.poll(()=>active(page)).not.toBe(previous);await expect(page.locator('#status')).toContainText('已连接');return active(page);
}
function captureCommands(page,commands,{dropAck=()=>false,holdCommand=()=>false,allowConnection=()=>true,sockets=[]}={}){
  return page.routeWebSocket('**/ws',route=>{
    sockets.push(route);if(!allowConnection()){route.close({code:1001,reason:'fixture offline'});return;}
    let sessionId;const server=route.connectToServer();
    route.onMessage(message=>{if(typeof message==='string'){const event=JSON.parse(message);if(event.type==='session.resume')sessionId=event.session_id;if(event.command_id){commands.push({sessionId,...event});if(holdCommand(event,sessionId))return;}}server.send(message);});
    server.onMessage(message=>{if(typeof message==='string' && JSON.parse(message).type==='command.ack' && dropAck(sessionId))return;route.send(message);});
  });
}

test.beforeAll(async()=>{
  upstream=http.createServer((request,response)=>{
    let body='';request.on('data',chunk=>body+=chunk);request.on('end',()=>{
      const input=JSON.parse(body).messages.filter(message=>message.role==='user').at(-1)?.content || '';
      response.writeHead(200,{'Content-Type':'text/event-stream'});
      const chunk=text=>'data: '+JSON.stringify({choices:[{delta:{content:text}}]})+'\n\n';
      if(input.includes('后台继续')){
        response.write(chunk('切换前开始，'));
        const timer=setTimeout(()=>{timers.delete(timer);response.end(chunk('切换后仍然完成：'+input)+'data: [DONE]\n\n');},1800);timers.add(timer);
      }else response.end(chunk('完整回复：'+input)+'data: [DONE]\n\n');
    });
  });
  await new Promise(resolve=>upstream.listen(0,'127.0.0.1',resolve));
  anonymous=await startServer();authenticated=await startServer(true);
  insecureBrowser=await chromium.launch({channel:'chromium',headless:true,args:['--no-proxy-server','--host-resolver-rules=MAP stream-agent-conversations.test 127.0.0.1']});
});
test.afterAll(async()=>{
  await insecureBrowser?.close();await Promise.all([stopServer(anonymous),stopServer(authenticated)]);
  for(const timer of timers)clearTimeout(timer);upstream?.closeAllConnections();if(upstream)await new Promise(resolve=>upstream.close(resolve));
});

test('a legacy single-session store upgrades without losing history, credentials or numeric audio entries',async({page})=>{
  await page.goto(anonymous.origin);await expect(page.locator('#status')).toContainText('已连接');
  await submit(page,'旧版本保存的会话');await completed(page);
  const before=await stored(page,'session'),sessionId=before.credentials.session_id;
  await page.goto(anonymous.origin+'/api/config');
  // Recreate the previous release's v2 layout: only state/session and globally
  // numeric PCM keys, with no conversation directory or archived snapshots.
  await page.evaluate(async before=>{
    const db=await new Promise((resolve,reject)=>{const request=indexedDB.open('stream-agent-v2',2);request.onsuccess=()=>resolve(request.result);request.onerror=()=>reject(request.error);});
    await new Promise((resolve,reject)=>{
      const tx=db.transaction(['state','audio'],'readwrite'),state=tx.objectStore('state');
      delete before.conversation;before.audio_pending=[{seq:12345,output_seq:1,generation:before.runs[0].id,event_id:'legacy-audio',length:2,pts_ms:0}];
      state.clear();state.put(before,'session');tx.objectStore('audio').put({...before.audio_pending[0],bytes:new Uint8Array([4,8]).buffer},12345);
      tx.oncomplete=resolve;tx.onabort=()=>reject(tx.error);
    });db.close();
  },before);
  await page.goto(anonymous.origin);await expect(page.locator('#status')).toContainText('已连接');
  expect(await active(page)).toBe(sessionId);await expect(conversation(page,sessionId)).toHaveAttribute('aria-pressed','true');
  await expect(page.locator('[data-run-id]')).toHaveCount(1);await expect(page.locator('#log')).toContainText('旧版本保存的会话');
  const restored=await stored(page,'session');expect(restored.credentials).toEqual(before.credentials);expect(restored.next_seq).toBe(before.next_seq);expect(restored.cursor).toBe(before.cursor);
  expect(restored.audio_pending).toHaveLength(1);expect((await stored(page,`conversation:${sessionId}`)).credentials).toEqual(before.credentials);
  const audio=await page.evaluate(sessionId=>new Promise((resolve,reject)=>{
    const request=indexedDB.open('stream-agent-v2',2);request.onsuccess=()=>{const db=request.result,tx=db.transaction('audio'),store=tx.objectStore('audio');let legacy,migrated;const a=store.get(12345),b=store.get([sessionId,12345]);a.onsuccess=()=>legacy=a.result;b.onsuccess=()=>migrated=b.result;tx.oncomplete=()=>{db.close();resolve({legacy:Boolean(legacy),bytes:migrated?Array.from(new Uint8Array(migrated.bytes)):null});};tx.onabort=()=>reject(tx.error);};request.onerror=()=>reject(request.error);
  }),sessionId);
  expect(audio).toEqual({legacy:false,bytes:[4,8]});
});

test('new conversations keep separate histories and sequence numbers across switching and refresh',async({page})=>{
  const commands=[];await captureCommands(page,commands);
  await page.goto(anonymous.origin);await expect(page.locator('#status')).toContainText('已连接');
  const first=await active(page);await submit(page,'第一个会话的提问');await completed(page);await page.locator('#text').fill('只属于A的未发送草稿');
  const second=await createConversation(page);await expect(page.locator('[data-run-id]')).toHaveCount(0);await expect(page.locator('#text')).toHaveValue('');
  await submit(page,'第二个会话的提问');await completed(page);await page.locator('#text').fill('只属于B的未发送草稿');
  await expect(page.locator('button[data-conversation-id]')).toHaveCount(2);
  await conversation(page,first).click();await expect(page.locator('#status')).toContainText('已连接');
  await expect(conversation(page,first)).toHaveAttribute('aria-pressed','true');await expect(conversation(page,second)).toHaveAttribute('aria-pressed','false');await expect(page.locator('#text')).toHaveValue('只属于A的未发送草稿');
  await expect(page.locator('[data-run-id]')).toHaveCount(1);await expect(page.locator('#log')).toContainText('第一个会话的提问');await expect(page.locator('#log')).not.toContainText('第二个会话的提问');
  await page.reload();await expect(page.locator('#status')).toContainText('已连接');expect(await active(page)).toBe(first);
  await conversation(page,second).click();await expect(page.locator('#log')).toContainText('第二个会话的提问');await expect(page.locator('[data-run-id]')).toHaveCount(1);
  expect(commands.filter(command=>command.type==='text.submit').map(command=>[command.sessionId,command.client_seq])).toEqual([[first,1],[second,1]]);
  expect((await stored(page,`conversation:${first}`)).next_seq).toBe(2);expect((await stored(page,`conversation:${second}`)).next_seq).toBe(2);
});

test('switching during generation keeps the old task running and replays its completed output',async({page})=>{
  const commands=[];await captureCommands(page,commands);
  await page.goto(anonymous.origin);await expect(page.locator('#status')).toContainText('已连接');
  const first=await active(page);await submit(page,'后台继续的独立任务');
  await expect(page.locator('[data-run-id]')).toHaveAttribute('data-run-status','RUNNING');await expect(page.locator('#log')).toContainText('切换前开始');
  const previous=await stored(page,'session'),second=await createConversation(page);
  await submit(page,'新会话也正常执行');await completed(page);
  await expect.poll(async()=>(await snapshot(page,previous)).runs[0]?.status).toBe('COMPLETED');
  expect(await active(page)).toBe(second);await expect(page.locator('#log')).not.toContainText('切换后仍然完成');
  await conversation(page,first).click();await expect(page.locator('[data-run-id]')).toHaveAttribute('data-run-status','COMPLETED');
  await expect(page.locator('#log')).toContainText('切换后仍然完成：后台继续的独立任务');await expect(page.locator('[data-run-id]')).toHaveCount(1);
  expect(commands.filter(command=>command.command_id).map(command=>[command.type,command.client_seq])).toEqual([['text.submit',1],['text.submit',1]]);
});

test('a command with a lost ACK stays with its old conversation and is deduplicated after switching back',async({page})=>{
  const commands=[];let heldSession,holdAck=true;
  await captureCommands(page,commands,{dropAck:sessionId=>holdAck && sessionId===heldSession});
  await page.goto(anonymous.origin);await expect(page.locator('#status')).toContainText('已连接');heldSession=await active(page);
  await submit(page,'已执行但是ACK丢失');await completed(page);await expect(page.locator('#pending')).toContainText('本地未确认命令 1');
  const pending=(await stored(page,'session')).pending[0];await createConversation(page);
  expect((await stored(page,`conversation:${heldSession}`)).pending[0].command_id).toBe(pending.command_id);
  await expect(page.locator('#pending')).toContainText('本地未确认命令 0');holdAck=false;
  await conversation(page,heldSession).click();await expect(page.locator('#pending')).toContainText('本地未确认命令 0');await completed(page);
  await expect(page.locator('[data-run-id]')).toHaveCount(1);const state=await stored(page,'session');
  expect((await snapshot(page,state)).expected_client_seq).toBe(2);expect((await snapshot(page,state)).runs).toHaveLength(1);
  expect(commands.filter(command=>command.command_id===pending.command_id).map(command=>[command.sessionId,command.client_seq])).toEqual([[heldSession,1],[heldSession,1]]);
});

test('offline pending commands survive a local conversation switch and send once when that conversation resumes',async({page,context})=>{
  const commands=[],sockets=[];let offline=false;await captureCommands(page,commands,{sockets,allowConnection:()=>!offline});
  await page.goto(anonymous.origin);await expect(page.locator('#status')).toContainText('已连接');
  const first=await active(page),second=await createConversation(page);await conversation(page,first).click();await expect(page.locator('#status')).toContainText('已连接');
  try{
    offline=true;await context.setOffline(true);await sockets.at(-1).close({code:1001,reason:'fixture offline'});await expect(page.locator('#status')).toContainText(/中断|错误/);
    await submit(page,'离线保存在原会话中的命令');await expect(page.locator('#pending')).toContainText('本地未确认命令 1');
    const pending=(await stored(page,'session')).pending[0];await conversation(page,second).click();
    await expect.poll(()=>active(page)).toBe(second);await expect(page.locator('#pending')).toContainText('本地未确认命令 0');
    expect((await stored(page,`conversation:${first}`)).pending[0].command_id).toBe(pending.command_id);
    offline=false;await context.setOffline(false);await expect(page.locator('#status')).toContainText('已连接',{timeout:15000});
    await conversation(page,first).click();await expect(page.locator('#pending')).toContainText('本地未确认命令 0');await completed(page);
    await expect(page.locator('[data-run-id]')).toHaveCount(1);expect(commands.filter(command=>command.command_id===pending.command_id).map(command=>command.client_seq)).toEqual([1]);
  }finally{offline=false;await context.setOffline(false);}
});

test('a failed creation leaves the selected conversation, credentials and saved output intact',async({page})=>{
  await page.goto(anonymous.origin);await expect(page.locator('#status')).toContainText('已连接');
  await submit(page,'新建失败仍需保留');await completed(page);const previous=await stored(page,'session');
  await page.route('**/api/sessions',route=>route.request().method()==='POST'?route.fulfill({status:503,contentType:'application/json',body:'{}'}):route.continue());
  await page.locator('#new-conversation').click();await expect(page.locator('#log')).toContainText(/创建会话失败|新建.*失败/);
  expect(await active(page)).toBe(previous.credentials.session_id);expect((await stored(page,'session')).credentials).toEqual(previous.credentials);
  await expect(conversation(page,previous.credentials.session_id)).toHaveAttribute('aria-pressed','true');await expect(page.locator('button[data-conversation-id]')).toHaveCount(1);
  await expect(page.locator('[data-run-id]')).toHaveCount(1);await expect(page.locator('#log')).toContainText('新建失败仍需保留');
  await submit(page,'创建失败后继续原会话');await completed(page);await expect(page.locator('[data-run-id]')).toHaveCount(2);
});

test('cancelled new-conversation login preserves the authenticated conversation and never persists the identity JWT',async({page})=>{
  await page.goto(authenticated.origin);await expect(page.locator('#identity-login')).toBeVisible();
  const jwt=token();await page.locator('#identity-token').fill(jwt);await page.locator('#identity-login button[type="submit"]').click();
  await expect(page.locator('#status')).toContainText('已连接');await submit(page,'登录取消前保存的内容');await completed(page);
  const previous=await stored(page,'session');await page.locator('#new-conversation').click();await expect(page.locator('#identity-login')).toBeVisible();
  await page.locator('#cancel-identity').click();await expect(page.locator('#identity-login')).toBeHidden();
  expect(await active(page)).toBe(previous.credentials.session_id);await expect(page.locator('button[data-conversation-id]')).toHaveCount(1);
  await expect(page.locator('#log')).toContainText('登录取消前保存的内容');await expect(conversation(page,previous.credentials.session_id)).toHaveAttribute('aria-pressed','true');
  await submit(page,'取消登录后继续原会话');await completed(page);await expect(page.locator('[data-run-id]')).toHaveCount(2);
  const all=await page.evaluate(()=>new Promise((resolve,reject)=>{const request=indexedDB.open('stream-agent-v2',2);request.onsuccess=()=>{const db=request.result,read=db.transaction('state').objectStore('state').getAll();read.onsuccess=()=>{resolve(JSON.stringify(read.result));db.close();};};request.onerror=()=>reject(request.error);}));expect(all).not.toContain(jwt);
});

test('a phone closes navigation before new-conversation authentication so login and cancellation stay reachable',async({page})=>{
  await page.setViewportSize({width:390,height:844});await page.goto(authenticated.origin);await expect(page.locator('#identity-login')).toBeVisible();
  await page.locator('#identity-token').fill(token());await page.locator('#identity-login button[type="submit"]').click();
  await expect(page.locator('#status')).toContainText('已连接');await submit(page,'手机上取消新建仍保留');await completed(page);const previous=await stored(page,'session');
  await page.getByRole('button',{name:'打开导航',exact:true}).click();await expect(page.locator('.sidebar')).toHaveClass(/is-open/);
  await page.locator('#new-conversation').click();await expect(page.locator('#identity-login')).toBeVisible();
  await expect(page.locator('.sidebar')).not.toHaveClass(/is-open/);await expect(page.locator('.sidebar-scrim')).toHaveCount(0);
  // A real click verifies the token input and cancel action are not behind the
  // mobile drawer or its full-screen scrim while authentication is pending.
  await page.locator('#identity-token').click();await expect(page.locator('#identity-token')).toBeFocused();await page.locator('#cancel-identity').click();
  await expect(page.locator('#identity-login')).toBeHidden();expect(await active(page)).toBe(previous.credentials.session_id);
  await expect(page.locator('#log')).toContainText('手机上取消新建仍保留');await expect(page.locator('[data-run-id]')).toHaveCount(1);
  await page.getByRole('button',{name:'打开导航',exact:true}).click();await expect(page.locator('button[data-conversation-id]')).toHaveCount(1);await expect(conversation(page,previous.credentials.session_id)).toHaveAttribute('aria-pressed','true');
});

test('reauthenticating an old conversation with the new conversation owner cannot overwrite its identity',async({page})=>{
  await page.goto(authenticated.origin);await expect(page.locator('#identity-login')).toBeVisible();
  await page.locator('#identity-token').fill(token('alice'));await page.locator('#identity-login button[type="submit"]').click();
  await expect(page.locator('#status')).toContainText('已连接');await submit(page,'Alice的已保存历史');await completed(page);
  const alice=await stored(page,'session'),aliceId=alice.credentials.session_id;
  await page.locator('#new-conversation').click();await expect(page.locator('#identity-login')).toBeVisible();
  await page.locator('#identity-token').fill(token('bob'));await page.locator('#identity-login button[type="submit"]').click();
  await expect.poll(()=>active(page)).not.toBe(aliceId);await expect(page.locator('#status')).toContainText('已连接');const bobId=await active(page);
  await page.route(`**/api/sessions/${aliceId}`,route=>route.request().method()==='GET'?route.fulfill({status:401,contentType:'application/json',body:'{}'}):route.continue());
  await conversation(page,aliceId).click();await expect(page.locator('#identity-login')).toBeVisible();
  await page.locator('#identity-token').fill(token('bob'));await page.locator('#identity-login button[type="submit"]').click();
  await expect(page.locator('#reconnect-session')).toBeVisible();await expect(page.locator('#log')).toContainText('原租户和用户');
  const protectedState=await stored(page,'session');expect(protectedState.credentials).toEqual(alice.credentials);expect(protectedState.next_seq).toBe(alice.next_seq);
  await expect(page.locator('#log')).toContainText('Alice的已保存历史');await expect(page.locator('[data-run-id]')).toHaveCount(1);
  await conversation(page,bobId).click();await expect(page.locator('#status')).toContainText('已连接');await submit(page,'Bob的独立会话仍可使用');await completed(page);
  expect(await active(page)).toBe(bobId);expect((await stored(page,`conversation:${aliceId}`)).credentials).toEqual(alice.credentials);
});

test('cancelling old-session reauthentication preserves its pending command and permits switching to another saved conversation',async({page})=>{
  let aliceId;const commands=[];await captureCommands(page,commands,{holdCommand:(event,sessionId)=>sessionId===aliceId && event.type==='text.submit' && event.client_seq===2});
  await page.goto(authenticated.origin);await expect(page.locator('#identity-login')).toBeVisible();
  // First login still requires an identity: there is no existing conversation
  // to preserve, so an authentication cancellation action is unavailable.
  await expect(page.locator('#cancel-identity')).toBeHidden();
  await page.locator('#identity-token').fill(token('alice'));await page.locator('#identity-login button[type="submit"]').click();
  await expect(page.locator('#status')).toContainText('已连接');aliceId=await active(page);
  await submit(page,'需要重新认证的旧历史');await completed(page);await submit(page,'旧会话未确认的原命令');await expect(page.locator('#pending')).toContainText('本地未确认命令 1');
  const previous=await stored(page,'session'),pending=previous.pending[0];
  await page.locator('#new-conversation').click();await expect(page.locator('#identity-login')).toBeVisible();
  await page.locator('#identity-token').fill(token('bob'));await page.locator('#identity-login button[type="submit"]').click();
  await expect.poll(()=>active(page)).not.toBe(aliceId);await expect(page.locator('#status')).toContainText('已连接');const bobId=await active(page);
  await page.route(`**/api/sessions/${aliceId}`,route=>route.request().method()==='GET'?route.fulfill({status:401,contentType:'application/json',body:'{}'}):route.continue());
  await conversation(page,aliceId).click();await expect(page.locator('#identity-login')).toBeVisible();await expect(page.locator('#cancel-identity')).toBeVisible();
  await page.locator('#cancel-identity').click();await expect(page.locator('#identity-login')).toBeHidden();
  expect(await active(page)).toBe(aliceId);const cancelled=await stored(page,'session');expect(cancelled.credentials).toEqual(previous.credentials);expect(cancelled.pending).toEqual(previous.pending);expect(cancelled.next_seq).toBe(previous.next_seq);
  await expect(page.locator('#pending')).toContainText('本地未确认命令 1');await expect(page.locator('#log')).toContainText('需要重新认证的旧历史');
  await conversation(page,bobId).click();await expect(page.locator('#status')).toContainText('已连接');await submit(page,'取消旧登录后继续另一个会话');await completed(page);
  expect(await active(page)).toBe(bobId);const preserved=await stored(page,`conversation:${aliceId}`);expect(preserved.credentials).toEqual(previous.credentials);expect(preserved.pending[0].command_id).toBe(pending.command_id);expect(preserved.pending[0].client_seq).toBe(2);
});

test('conversation renaming renders plain text and survives reload without changing the session identity',async({page})=>{
  await page.goto(anonymous.origin);await expect(page.locator('#status')).toContainText('已连接');
  await submit(page,'待重命名会话');await completed(page);const sessionId=await active(page),name='<img src=x onerror="window.__conversationExecuted=true">';
  page.once('dialog',dialog=>dialog.accept(name));
  await page.getByRole('button',{name:/^重命名对话 /}).first().click();
  await expect(conversation(page,sessionId)).toContainText(name);await expect(conversation(page,sessionId).locator('img,script,[onerror]')).toHaveCount(0);
  expect(await page.evaluate(()=>window.__conversationExecuted)).toBeUndefined();
  await page.reload();await expect(page.locator('#status')).toContainText('已连接');expect(await active(page)).toBe(sessionId);
  await expect(conversation(page,sessionId)).toContainText(name);await expect(page.locator('[data-run-id]')).toHaveCount(1);expect(await page.evaluate(()=>window.__conversationExecuted)).toBeUndefined();
});

test('IP HTTP conversation creation and switching retain a single writer across tabs',async()=>{
  const context=await insecureBrowser.newContext(),origin=`http://stream-agent-conversations.test:${anonymous.port}`;
  try{
    const owner=await context.newPage();await owner.goto(origin);await expect(owner.locator('#status')).toContainText('已连接');
    expect(await owner.evaluate(()=>({secure:isSecureContext,locks:typeof navigator.locks}))).toEqual({secure:false,locks:'undefined'});
    const first=await active(owner);await submit(owner,'HTTP第一会话');await completed(owner);const second=await createConversation(owner);
    const contender=await context.newPage();await contender.goto(origin);await expect(contender.locator('#log')).toContainText('另一个标签页');
    await expect(contender.locator('#new-conversation')).toBeDisabled();
    await conversation(owner,first).click();await expect(owner.locator('#status')).toContainText('已连接');await expect(owner.locator('#log')).toContainText('HTTP第一会话');
    await conversation(owner,second).click();await expect(owner.locator('#status')).toContainText('已连接');await submit(owner,'HTTP第二会话');await completed(owner);
    await owner.close();await contender.reload();await expect(contender.locator('#status')).toContainText('已连接');expect(await active(contender)).toBe(second);
    await expect(contender.locator('button[data-conversation-id]')).toHaveCount(2);await expect(contender.locator('#log')).toContainText('HTTP第二会话');
    await conversation(contender,first).click();await expect(contender.locator('#log')).toContainText('HTTP第一会话');
  }finally{await context.close();}
});
