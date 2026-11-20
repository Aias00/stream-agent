import {test,expect,chromium} from '@playwright/test';
import {spawn} from 'node:child_process';
import {mkdtempSync,openSync,closeSync,existsSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {once} from 'node:events';
import net from 'node:net';

let server,browser,origin,directory;
const java=process.env.JAVA_HOME?join(process.env.JAVA_HOME,'bin/java'):existsSync('/opt/homebrew/opt/openjdk@21/bin/java')?'/opt/homebrew/opt/openjdk@21/bin/java':'java';
test.beforeAll(async()=>{
  directory=mkdtempSync(join(tmpdir(),'stream-agent-http-'));
  const socket=net.createServer();await new Promise(resolve=>socket.listen(0,'127.0.0.1',resolve));const port=socket.address().port;await new Promise(resolve=>socket.close(resolve));
  const fd=openSync(join(directory,'server.log'),'a');
  server=spawn(java,['-jar',(process.env.AGENT_TEST_JAR || 'target/stream-agent-0.1.0-SNAPSHOT.jar'),`--server.port=${port}`,'--agent.grpc.port=0','--agent.models.mode=fake','--agent.kafka.enabled=false',`--spring.datasource.url=jdbc:h2:file:${join(directory,'database')};MODE=MySQL;WRITE_DELAY=0;MAX_COMPACT_TIME=60000;DB_CLOSE_ON_EXIT=FALSE`],{stdio:['ignore',fd,fd]});closeSync(fd);
  await expect.poll(async()=>{try{return(await fetch(`http://127.0.0.1:${port}/api/config`)).status;}catch{return 0;}},{timeout:25000}).toBe(200);
  // A non-localhost HTTP origin is an actual insecure context, even though its
  // test-only DNS mapping keeps the fixture bound to loopback.
  origin=`http://stream-agent-http.test:${port}`;
  browser=await chromium.launch({channel:'chromium',headless:true,args:['--no-proxy-server','--host-resolver-rules=MAP stream-agent-http.test 127.0.0.1']});
});
test.afterAll(async()=>{
  await browser?.close();
  if(server && server.exitCode===null){const exited=once(server,'exit');server.kill('SIGKILL');await exited;}
});

async function submit(page,text){await page.locator('#text').fill(text);await page.locator('#send').click();}

test('non-secure HTTP preserves text, durable state and refresh recovery without Web Locks or randomUUID',async()=>{
  const context=await browser.newContext();
  try{
    const page=await context.newPage();await page.goto(origin);
    expect(await page.evaluate(()=>({secure:isSecureContext,locks:typeof navigator.locks,randomUUID:typeof crypto.randomUUID,indexedDB:typeof indexedDB,getRandomValues:typeof crypto.getRandomValues}))).toEqual({secure:false,locks:'undefined',randomUUID:'undefined',indexedDB:'object',getRandomValues:'function'});
    await expect(page.locator('#status')).toContainText('已连接');
    await page.locator('details.voice-options > summary').click();
    await expect(page.locator('#record')).toBeDisabled();
    await expect(page.locator('#record')).toHaveAttribute('title','录音需要 HTTPS 或本机地址');
    await submit(page,'HTTP IP 入口的可靠文字');
    await expect(page.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','COMPLETED');
    await expect(page.locator('#pending')).toContainText('本地未确认命令 0');
    await page.reload();await expect(page.locator('#status')).toContainText('已连接');
    await expect(page.locator('#log')).toContainText('HTTP IP 入口的可靠文字');
    await expect(page.locator('[data-run-id]')).toHaveCount(1);
    await expect(page.locator('[data-run-id]')).toHaveAttribute('data-run-status','COMPLETED');
  }finally{await context.close();}
});

test('non-secure HTTP reconnect replays output produced while the connection is silent',async()=>{
  const context=await browser.newContext();
  try{
    const page=await context.newPage();let connections=0,silent=false,pongs=0;
    await page.route('**/api/config',async route=>{const response=await route.fetch({url:route.request().url().replace('stream-agent-http.test','127.0.0.1')});const config=await response.json();config.transport={...config.transport,heartbeat_interval_ms:200,heartbeat_timeout_ms:800};await route.fulfill({response,json:config});});
    await page.routeWebSocket('**/ws',route=>{
      connections++;if(connections>1)silent=false;
      const server=route.connectToServer();
      server.onMessage(message=>{if(typeof message==='string' && JSON.parse(message).type==='heartbeat.pong')pongs++;if(!silent)route.send(message);});
    });
    await page.goto(origin);await expect(page.locator('#status')).toContainText('已连接');await expect.poll(()=>pongs).toBeGreaterThan(0);
    silent=true;await submit(page,'断开期间继续执行并补回文字');
    await expect.poll(()=>connections,{timeout:10000}).toBeGreaterThan(1);
    await expect(page.locator('#pending')).toContainText('本地未确认命令 0');
    await expect(page.locator('[data-run-id]')).toHaveCount(1);
    await expect(page.locator('[data-run-id]')).toContainText('断开期间继续执行并补回文字');
    await expect(page.locator('[data-run-id]')).toHaveAttribute('data-run-status','COMPLETED');
  }finally{await context.close();}
});

test('non-secure HTTP admits one writer and releases ownership when its tab closes',async()=>{
  const context=await browser.newContext();
  try{
    const owner=await context.newPage();await owner.goto(origin);await expect(owner.locator('#status')).toContainText('已连接');
    await submit(owner,'唯一写入者的已保存历史');await expect(owner.locator('[data-run-id]')).toHaveAttribute('data-run-status','COMPLETED');
    const contender=await context.newPage();await contender.goto(origin);await expect(contender.locator('#log')).toContainText('另一个标签页');
    await contender.close();await owner.close();
    const replacement=await context.newPage();await replacement.goto(origin);await expect(replacement.locator('#status')).toContainText('已连接');
    await expect(replacement.locator('[data-run-id]')).toHaveCount(1);await expect(replacement.locator('#log')).toContainText('唯一写入者的已保存历史');
    await submit(replacement,'关闭原页面后接管');await expect(replacement.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','COMPLETED');
    await expect(replacement.locator('[data-run-id]')).toHaveCount(2);
  }finally{await context.close();}
});

test('an expired HTTP writer cannot overwrite the replacement after its frozen tab resumes',async()=>{
  const context=await browser.newContext();let lifecycle;
  const readLocal=page=>page.evaluate(()=>new Promise((resolve,reject)=>{
    const open=indexedDB.open('stream-agent-v2');open.onerror=()=>reject(open.error);
    open.onsuccess=()=>{const db=open.result,tx=db.transaction('state'),store=tx.objectStore('state'),session=store.get('session'),writer=store.get('writer-lock');let state,lease;
      session.onsuccess=()=>{state=session.result;};writer.onsuccess=()=>{lease=writer.result;};
      tx.oncomplete=()=>{db.close();resolve({state,lease});};tx.onabort=()=>{db.close();reject(tx.error);};
    };
  }));
  try{
    const previous=await context.newPage();let cachedLease;
    await test.step('save the old writer identity and completed history',async()=>{
      await previous.goto(origin);await expect(previous.locator('#status')).toContainText('已连接');
      await submit(previous,'冻结前保存的文字');await expect(previous.locator('[data-run-id]')).toHaveAttribute('data-run-status','COMPLETED');
      cachedLease=(await readLocal(previous)).lease;expect(cachedLease.owner).toBeTruthy();
    },{timeout:10000});
    const replacement=await context.newPage();
    await test.step('freeze the old page and expire its persisted lease',async()=>{
      lifecycle=await context.newCDPSession(previous);await lifecycle.send('Page.setWebLifecycleState',{state:'frozen'});
      await replacement.goto(origin+'/api/config');
      // Expire the persisted lease while the old page's cached owner/epoch and
      // timers remain frozen. No wall-clock wait is needed for this takeover.
      await replacement.evaluate(()=>new Promise((resolve,reject)=>{
        const open=indexedDB.open('stream-agent-v2');open.onerror=()=>reject(open.error);
        open.onsuccess=()=>{const db=open.result,tx=db.transaction('state','readwrite'),store=tx.objectStore('state'),get=store.get('writer-lock');
          get.onsuccess=()=>{if(!get.result){tx.abort();return;}store.put({...get.result,expiresAt:Date.now()-1},'writer-lock');};
          tx.oncomplete=()=>{db.close();resolve();};tx.onabort=()=>{db.close();reject(tx.error || new Error('Writer lease missing'));};
        };
      }));
    },{timeout:10000});
    let before;
    await test.step('the replacement acquires a newer writer epoch',async()=>{
      await replacement.goto(origin);await expect(replacement.locator('#status')).toContainText('已连接');
      before=await readLocal(replacement);expect(before.lease.owner).not.toBe(cachedLease.owner);expect(before.lease.epoch).toBeGreaterThan(cachedLease.epoch);
      expect(before.state.pending).toEqual([]);expect(before.state.next_seq).toBe(2);
    },{timeout:10000});
    await test.step('a resumed stale owner is rejected by the transaction fence even with a valid cached deadline',async()=>{
      await lifecycle.send('Page.setWebLifecycleState',{state:'active'});lifecycle=null;
      const attempted=await previous.evaluate(async cached=>{
        const {WriterLease,uuid}=await import('/client-ownership.js');
        const db=await new Promise((resolve,reject)=>{const open=indexedDB.open('stream-agent-v2');open.onsuccess=()=>resolve(open.result);open.onerror=()=>reject(open.error);});
        // The real UI may already be stopped when its renewal timer resumes.
        // Reconstruct its captured ownership identity with an unexpired local
        // deadline to exercise owner/epoch fencing independently of that race.
        const stale=new WriterLease(db);Object.assign(stale,{owner:cached.owner,epoch:cached.epoch,held:true,expiresAt:Date.now()+15000,deadline:performance.now()+15000});
        const cachedValid=stale.check();
        const result=await new Promise(resolve=>{
          const tx=db.transaction('state','readwrite'),store=tx.objectStore('state');let rejection;
          stale.assert(tx,()=>{
            const get=store.get('session');get.onsuccess=()=>{const state=get.result;state.pending.push({type:'text.submit',text:'旧写入者复活后不得发送',command_id:uuid(),client_seq:state.next_seq,delivery:'never_sent'});state.next_seq++;store.put(state,'session');};
          },error=>{rejection=error.name;});
          tx.oncomplete=()=>resolve({committed:true,rejection,cachedValid});tx.onabort=tx.onerror=()=>resolve({committed:false,rejection,cachedValid});
        });db.close();return result;
      },cachedLease);
      expect(attempted).toEqual({committed:false,rejection:'WriterOwnershipError',cachedValid:true});
      await expect(previous.locator('#log')).toContainText(/租约|写入|标签页|停止/);
      await expect(previous.locator('#text')).toBeDisabled();await expect(previous.locator('#send')).toBeDisabled();await expect(previous.locator('#new-conversation')).toBeDisabled();
      // A disabled control must not be filled or clicked through Playwright:
      // stopping the stale page is the intended behavior. Dispatching a stale
      // form event still cannot enqueue a command through the stopped UI.
      await previous.locator('#chat').evaluate(form=>form.dispatchEvent(new Event('submit',{bubbles:true,cancelable:true})));
      const after=await readLocal(replacement);expect(after.state.pending).toEqual(before.state.pending);expect(after.state.next_seq).toBe(before.state.next_seq);expect(after.state.runs).toEqual(before.state.runs);
      expect(after.lease.owner).toBe(before.lease.owner);expect(after.lease.epoch).toBe(before.lease.epoch);
    },{timeout:10000});
    await test.step('the replacement submits once without any stale run or sequence change',async()=>{
      await submit(replacement,'新写入者继续提交');await expect(replacement.locator('[data-run-id]')).toHaveCount(2);await expect(replacement.locator('[data-run-id]').last()).toHaveAttribute('data-run-status','COMPLETED');
      const {state}=await readLocal(replacement);expect(state.pending).toEqual([]);expect(state.next_seq).toBe(3);
      const inputs=['冻结前保存的文字','新写入者继续提交'];expect(state.runs.map(run=>run.input)).toEqual(inputs);
      const snapshot=await replacement.evaluate(async credentials=>(await fetch('/api/sessions/'+credentials.session_id,{headers:{Authorization:'Bearer '+credentials.resume_token,'X-Client-Stream':credentials.client_stream_id}})).json(),state.credentials);
      expect(snapshot.expected_client_seq).toBe(3);expect(snapshot.runs.map(run=>run.input_text).sort()).toEqual([...inputs].sort());
    },{timeout:10000});
  }finally{if(lifecycle)await lifecycle.send('Page.setWebLifecycleState',{state:'active'}).catch(()=>{});await context.close();}
});
