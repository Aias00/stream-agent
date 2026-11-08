import {test,expect} from '@playwright/test';
import http from 'node:http';
import {readFileSync} from 'node:fs';

let server,origin;
test.beforeAll(async()=>{
  server=http.createServer((request,response)=>{
    if(request.url==='/channel-transport.js'){response.writeHead(200,{'Content-Type':'text/javascript'});response.end(readFileSync('src/main/resources/static/channel-transport.js'));return;}
    if(request.url==='/durable-client.js'){response.writeHead(200,{'Content-Type':'text/javascript'});response.end(readFileSync('src/main/resources/static/durable-client.js'));return;}
    if(request.url==='/account-storage.js'){response.writeHead(200,{'Content-Type':'text/javascript'});response.end(readFileSync('src/main/resources/static/account-storage.js'));return;}
    if(request.url==='/api/identity'){response.writeHead(200,{'Content-Type':'application/json'});response.end(JSON.stringify({tenant:'fixture-tenant',user:'fixture-user',displayName:'Fixture',accountKey:'a'.repeat(64),expiresAt:Date.now()+3600000}));return;}
    if(request.url==='/client-ownership.js'){response.writeHead(200,{'Content-Type':'text/javascript'});response.end(readFileSync('src/main/resources/static/client-ownership.js'));return;}
    if(request.url==='/api/config'){response.writeHead(200,{'Content-Type':'application/json'});response.end(JSON.stringify({auth_required:true,transport:{connect_timeout_ms:150}}));return;}
    if(request.url==='/api/sessions'){request.resume();response.writeHead(200,{'Content-Type':'application/json'});response.end(JSON.stringify({session_id:'fixture-session',resume_token:'fixture-capability',client_stream_id:'fixture-stream'}));return;}
    if(request.url==='/hanging-json'){response.writeHead(200,{'Content-Type':'application/json'});response.write('{');return;}
    if(request.url==='/api/sessions/fixture-session/agents'){response.writeHead(200,{'Content-Type':'application/json'});response.end('{"items":[]}');return;}
    if(request.url.startsWith('/api/sessions/')){response.writeHead(200,{'Content-Type':'application/json'});response.end('{}');return;}
    response.writeHead(200,{'Content-Type':'text/html'});response.end('<!doctype html><title>Client lifecycle fixture</title>');
  });
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));origin=`http://127.0.0.1:${server.address().port}`;
});
test.afterAll(async()=>{server.closeAllConnections();await new Promise(resolve=>server.close(resolve));});
async function subject(page){
  await page.goto(origin);
  await page.evaluate(async()=>{
    const {DurableClient}=await import('/durable-client.js');window.errors=[];window.opens=0;
    window.subject=new DurableClient({onError:error=>errors.push({name:error.name,message:error.message}),onStatus(){},onState(){},onDisconnect(){},authenticate:async()=> 'fixture-token'});
    subject.transport.connect_timeout_ms=150;subject.authRequired=true;subject.identityToken='fixture-token';subject.account={tenant:'fixture-tenant',user:'fixture-user',displayName:'Fixture',accountKey:'a'.repeat(64),expiresAt:Date.now()+3600000};
    subject.state={credentials:{session_id:'fixture-session',resume_token:'fixture-capability',client_stream_id:'fixture-stream'},pending:[{command_id:'keep-this-id',client_seq:1,text:'queued'}]};
    subject.openSocket=()=>opens++;
  });
}

test('a requeued run persists its waiting status and resumes with the same cursor and identity',async({page})=>{
  let socket;const commands=[];
  await page.routeWebSocket('**/ws',route=>{
    socket=route;route.onMessage(message=>{
      const event=JSON.parse(message);commands.push(event);
      if(event.type==='session.resume')route.send(JSON.stringify({type:'session.ready',expected_client_seq:1,connection_epoch:1}));
    });
  });
  await subject(page);
  await page.evaluate(async()=>{
    const {openChatDatabase}=await import('/account-storage.js');const {WriterLease}=await import('/client-ownership.js');
    subject.db=await openChatDatabase('stream-agent-capacity-wait-fixture');subject.writer=new WriterLease(subject.db);await subject.writer.acquire();
    const initial=subject.state;await subject.change(state=>Object.assign(state,initial),{sessionId:null});
    delete subject.openSocket;subject.authRequired=false;subject.onEvent=()=>{};subject.transport.connect_timeout_ms=3000;subject.flush=()=>{};subject.connect();
  });
  await expect.poll(()=>page.evaluate(()=>subject.ready)).toBe(true);
  for(const event of [
    {type:'run.created',server_seq:1,text:'original input'},
    {type:'generation.started',server_seq:2},
    {type:'run.requeued',server_seq:3,text:'capacity waiting'}
  ])socket.send(JSON.stringify({...event,run_id:'same-run'}));
  await expect.poll(()=>page.evaluate(()=>subject.state.cursor)).toBe(3);
  expect(await page.evaluate(()=>subject.state.runs)).toEqual([{id:'same-run',input:'original input',text:'',status:'CREATED'}]);
  const saved=await page.evaluate(()=>new Promise((resolve,reject)=>{
    const tx=subject.db.transaction('state','readonly'),request=tx.objectStore('state').get('session');request.onsuccess=()=>resolve(request.result);request.onerror=()=>reject(request.error);
  }));
  expect(saved.cursor).toBe(3);expect(saved.runs).toEqual([{id:'same-run',input:'original input',text:'',status:'CREATED'}]);expect(saved.pending).toEqual([{command_id:'keep-this-id',client_seq:1,text:'queued'}]);
  socket.send(JSON.stringify({type:'run.requeued',server_seq:3,run_id:'same-run'}));
  socket.send(JSON.stringify({type:'generation.started',server_seq:4,run_id:'same-run'}));
  await expect.poll(()=>page.evaluate(()=>({cursor:subject.state.cursor,status:subject.state.runs[0].status,count:subject.state.runs.length}))).toEqual({cursor:4,status:'RUNNING',count:1});
  expect(commands.some(event=>event.type==='text.submit'||event.type==='run.retry')).toBe(false);expect(await page.evaluate(()=>errors)).toEqual([]);
  await page.evaluate(()=>subject.stop());
});

test('server heartbeat is answered with timers paused and the business queue blocked',async({page})=>{
  let socket;const heartbeats=[];
  await page.routeWebSocket('**/ws',route=>{
    socket=route;
    route.onMessage(message=>{
      const event=JSON.parse(message);
      if(event.type==='session.resume')route.send(JSON.stringify({type:'session.ready',expected_client_seq:1,connection_epoch:1}));
      if(event.type==='heartbeat')heartbeats.push(event);
    });
  });
  await subject(page);
  await page.evaluate(()=>{
    delete subject.openSocket;subject.authRequired=false;
    subject.transport.connect_timeout_ms=3000;
    Object.assign(subject.state,{cursor:0,played:{},discarded:{}});
    subject.change=async fn=>subject.state=fn(subject.state);subject.flush=()=>{};subject.ack=()=>{};
    subject.connect();
  });
  await expect.poll(()=>page.evaluate(()=>subject.ready)).toBe(true);
  await page.evaluate(()=>{clearInterval(subject.heartbeat);subject.chain=new Promise(()=>{});});
  socket.send(JSON.stringify({type:'heartbeat.ping',request_id:'server-probe',server_seq:0}));
  await expect.poll(()=>heartbeats).toEqual([{type:'heartbeat',request_id:'server-probe'}]);
  expect(await page.evaluate(()=>errors)).toEqual([]);
  expect(await page.evaluate(()=>subject.state.cursor)).toBe(0);
  expect(await page.evaluate(()=>subject.state.pending)).toEqual([{command_id:'keep-this-id',client_seq:1,text:'queued'}]);
  await page.evaluate(()=>subject.stop());
});

test('idle recovery retries do not accumulate errors and preserve pending commands',async({page})=>{
  let connections=0,pongs=0;
  await page.routeWebSocket('**/ws',socket=>{
    const attempt=++connections;
    socket.onMessage(message=>{
      const event=JSON.parse(message);
      if(event.type==='session.resume')socket.send(JSON.stringify({type:'session.ready',expected_client_seq:1,connection_epoch:attempt}));
      if(event.type==='heartbeat'){
        if(attempt<=3)socket.send(JSON.stringify({type:'recovery.error',text:'Connection interrupted, overloaded, or superseded; reconnect to replay committed output.'}));
        else {pongs++;socket.send(JSON.stringify({type:'heartbeat.pong',request_id:event.request_id}));}
      }
    });
  });
  await subject(page);
  await page.evaluate(()=>{
    window.statuses=[];subject.onStatus=status=>statuses.push(status);
    delete subject.openSocket;subject.authRequired=false;
    subject.transport={...subject.transport,heartbeat_interval_ms:100,heartbeat_timeout_ms:500,connect_timeout_ms:3000};
    subject.state.played={};subject.state.discarded={};
    // Isolate socket lifecycle from IndexedDB persistence and command submission.
    subject.change=async fn=>subject.state=fn(subject.state);subject.flush=()=>{};subject.ack=()=>{};
    subject.connect();
  });
  await expect.poll(()=>pongs,{timeout:12000}).toBeGreaterThanOrEqual(7);
  expect(connections).toBe(4);
  expect(await page.evaluate(()=>errors)).toEqual([]);
  expect(await page.evaluate(()=>statuses.filter(status=>status.includes('连接中断')).length)).toBe(3);
  expect(await page.evaluate(()=>statuses.at(-1))).toBe('已连接 · 历史已恢复');
  expect(await page.evaluate(()=>subject.state.pending)).toEqual([{command_id:'keep-this-id',client_seq:1,text:'queued'}]);
  await page.evaluate(()=>subject.stop());
});

test('initial config and session creation time out without waiting for a browser network failure',async({page})=>{
  for(const path of ['/api/config','/api/sessions']){
    await subject(page);await page.route(origin+path,()=>{});
    await page.evaluate(()=>{subject.start().catch(error=>errors.push({name:error.name,message:error.message}));});
    await expect.poll(()=>page.evaluate(()=>errors.map(error=>error.name))).toContain('TimeoutError');
    expect(await page.evaluate(()=>opens)).toBe(0);await page.evaluate(()=>subject.stop());await page.unroute(origin+path);
  }
});

test('HTTP timeout covers a stalled JSON response body',async({page})=>{
  await subject(page);
  const error=await page.evaluate(async()=>{try{await subject.request('/hanging-json',{},true);return null;}catch(error){return error.name;}});
  expect(error).toBe('TimeoutError');expect(await page.evaluate(()=>subject.httpControllers.size)).toBe(0);
});

test('a hanging identity check aborts and retries with the pending command intact',async({page})=>{
  await subject(page);let checks=0;
  await page.route('**/api/sessions/fixture-session',route=>{checks++;if(checks===1)return;return route.fulfill({status:200,contentType:'application/json',body:'{}'});});
  await page.evaluate(()=>{subject.connect();});
  await expect.poll(()=>page.evaluate(()=>opens),{timeout:5000}).toBe(1);
  expect(checks).toBe(2);expect(await page.evaluate(()=>errors.map(error=>error.name))).toContain('TimeoutError');
  expect(await page.evaluate(()=>subject.state.pending)).toEqual([{command_id:'keep-this-id',client_seq:1,text:'queued'}]);
});

for(const option of ['refreshIdentity','renewIdentity'])test(`503 during ${option} retries without prompting or losing pending work`,async({page})=>{
  await subject(page);let checks=0;
  await page.route('**/api/sessions/fixture-session',route=>{checks++;return route.fulfill({status:checks===1?503:200,contentType:'application/json',body:'{}'});});
  await page.evaluate(option=>{window.prompts=0;subject.authenticate=async()=>{prompts++;return null;};subject.connect({[option]:true});},option);
  await expect.poll(()=>page.evaluate(()=>opens),{timeout:5000}).toBe(1);
  expect(await page.evaluate(()=>prompts)).toBe(0);expect(checks).toBe(2);
  expect(await page.evaluate(()=>subject.identityToken)).toBe('fixture-token');
  expect(await page.evaluate(()=>subject.state.pending)).toEqual([{command_id:'keep-this-id',client_seq:1,text:'queued'}]);
});

test('login waiting has no HTTP deadline and a hanging identity refresh retries',async({page})=>{
  await subject(page);let refreshes=0;
  await page.route('**/api/sessions/fixture-session',route=>route.fulfill({status:401,contentType:'application/json',body:'{}'}));
  await page.route('**/api/sessions/fixture-session/identity',route=>{refreshes++;if(refreshes===1)return;return route.fulfill({status:200,contentType:'application/json',body:'{}'});});
  await page.evaluate(()=>{subject.authenticate=async()=>{if(window.loginSupplied)return 'fixture-token';return new Promise(resolve=>{window.finishLogin=()=>{window.loginSupplied=true;resolve('fixture-token');};});};subject.connect({refreshIdentity:true});});
  await expect.poll(()=>page.evaluate(()=>Boolean(window.finishLogin))).toBe(true);
  await page.waitForTimeout(500);
  expect(refreshes).toBe(0);expect(await page.evaluate(()=>errors)).toEqual([]);
  await page.evaluate(()=>finishLogin());
  await expect.poll(()=>page.evaluate(()=>opens),{timeout:5000}).toBe(1);
  expect(refreshes).toBe(2);expect(await page.evaluate(()=>errors.map(error=>error.name))).toContain('TimeoutError');
});

test('stop aborts HTTP and a superseded connect cannot open or schedule a stale connection',async({page})=>{
  await subject(page);let checks=0;
  await page.route('**/api/sessions/fixture-session',route=>{checks++;if(checks===1 || checks===3)return;return route.fulfill({status:200,contentType:'application/json',body:'{}'});});
  await page.evaluate(()=>{window.previous=subject.connect();});await expect.poll(()=>checks).toBe(1);
  await page.evaluate(async()=>{await subject.connect();await previous;});
  // Catalog refresh intentionally runs in the background after the socket opens.
  await expect.poll(()=>page.evaluate(()=>({opens,errors,checking:subject.identityCheck,requests:subject.httpControllers.size}))).toEqual({opens:1,errors:[],checking:false,requests:0});
  await page.evaluate(()=>{window.stopping=subject.connect();});await expect.poll(()=>checks).toBe(3);
  await page.evaluate(async()=>{subject.stop();await stopping;});
  expect(await page.evaluate(()=>({opens,errors,checking:subject.identityCheck,requests:subject.httpControllers.size}))).toEqual({opens:1,errors:[],checking:false,requests:0});
  await page.waitForTimeout(1100);expect(checks).toBe(3);
});

test('a same-owner login resolving after writer takeover cannot refresh an identity',async({page})=>{
  await subject(page);let refreshes=0;
  page.on('request',request=>{if(request.method()==='POST' && request.url().endsWith('/identity'))refreshes++;});
  await page.evaluate(async()=>{
    const {openChatDatabase}=await import('/account-storage.js');const {WriterLease}=await import('/client-ownership.js');
    subject.db=await openChatDatabase('stream-agent-account-'+subject.account.accountKey);subject.writer=new WriterLease(subject.db);await subject.writer.acquire();const current=subject.state;await subject.change(state=>Object.assign(state,current),{sessionId:null});
    subject.authenticate=()=>new Promise(resolve=>{window.finishLogin=resolve;});window.connecting=subject.connect({refreshIdentity:true});
  });
  await expect.poll(()=>page.evaluate(()=>typeof finishLogin)).toBe('function');
  await page.evaluate(async()=>{
    const {openChatDatabase}=await import('/account-storage.js');const {WriterLease}=await import('/client-ownership.js');window.replacementDB=await openChatDatabase(subject.db.name);
    await new Promise((resolve,reject)=>{const tx=replacementDB.transaction('state','readwrite'),store=tx.objectStore('state'),get=store.get('writer-lock');get.onsuccess=()=>store.put({...get.result,expiresAt:Date.now()-1},'writer-lock');tx.oncomplete=resolve;tx.onabort=()=>reject(tx.error);});
    subject.writer.expiresAt=Date.now()-1;window.replacementLease=new WriterLease(replacementDB);await replacementLease.acquire();finishLogin('fixture-token');await connecting;
  });
  expect(refreshes).toBe(0);expect(await page.evaluate(()=>opens)).toBe(0);
  expect(await page.evaluate(()=>new Promise(resolve=>{const get=replacementDB.transaction('state').objectStore('state').get('writer-lock');get.onsuccess=()=>resolve(get.result.owner===replacementLease.owner);}))).toBe(true);
  await page.evaluate(async()=>{subject.stop();await replacementLease.release();replacementDB.close();subject.db.close();});
});

test('a hanging Agent catalog does not delay the socket and is aborted on stop',async({page})=>{
  await subject(page);let catalogues=0;
  await page.route('**/api/sessions/fixture-session/agents',()=>{catalogues++;});
  await page.evaluate(()=>{subject.transport.connect_timeout_ms=10000;window.published=[];subject.onAgents=items=>published.push(items);subject.connect();});
  await expect.poll(()=>catalogues).toBe(1);await expect.poll(()=>page.evaluate(()=>opens)).toBe(1);
  expect(await page.evaluate(()=>subject.httpControllers.size)).toBe(1);
  const aborted=page.waitForEvent('requestfailed',request=>request.url().endsWith('/api/sessions/fixture-session/agents'));
  await page.evaluate(()=>subject.stop());await aborted;
  await expect.poll(()=>page.evaluate(()=>subject.httpControllers.size)).toBe(0);
  expect(await page.evaluate(()=>({opens,errors,published}))).toEqual({opens:1,errors:[],published:[[],[]]});
});

test('an Agent catalog response from the previous conversation cannot publish after a persisted switch',async({page})=>{
  await subject(page);let oldCatalog;
  await page.route('**/api/sessions/fixture-session/agents',route=>{oldCatalog=route;});
  await page.route('**/api/sessions/next-session/agents',route=>route.fulfill({status:200,contentType:'application/json',body:'{"items":[{"id":"next-agent","name":"新会话的 Agent"}]}'}));
  await page.evaluate(async()=>{
    const {WriterLease}=await import('/client-ownership.js');
    subject.db=await new Promise((resolve,reject)=>{const request=indexedDB.open('stream-agent-v2',2);request.onupgradeneeded=()=>{request.result.createObjectStore('state');request.result.createObjectStore('audio');};request.onsuccess=()=>resolve(request.result);request.onerror=()=>reject(request.error);});
    subject.writer=new WriterLease(subject.db);await subject.writer.acquire();
    const current=subject.state;await subject.change(state=>Object.assign(state,current),{sessionId:null});
    subject.transport.connect_timeout_ms=10000;window.published=[];subject.onAgents=items=>published.push(items);
    window.previousCatalog=subject.loadAgents();
  });
  await expect.poll(()=>Boolean(oldCatalog)).toBe(true);
  await page.evaluate(async()=>{
    const next={...subject.state,credentials:{session_id:'next-session',resume_token:'next-capability',client_stream_id:'next-stream'},pending:[]};
    await subject.activateConversation('next-session',{state:next});await subject.loadAgents();
  });
  await oldCatalog.fulfill({status:200,contentType:'application/json',body:'{"items":[{"id":"old-private-agent","name":"旧身份的私有 Agent"}]}'});
  await page.evaluate(async()=>{await previousCatalog;});
  expect(await page.evaluate(()=>({session:subject.state.credentials.session_id,agents:subject.agents,published,requests:subject.httpControllers.size}))).toEqual({session:'next-session',agents:[{id:'next-agent',name:'新会话的 Agent'}],published:[[],[{id:'next-agent',name:'新会话的 Agent'}]],requests:0});
  await page.evaluate(async()=>{subject.stop();await subject.writer.release();subject.db.close();});
});
test('channel adoption repairs old history counters and a later sequence fault rebuilds without submitting tasks',async({page})=>{
 await subject(page);await page.evaluate(async()=>{
  const {openChatDatabase}=await import('/account-storage.js');const {WriterLease}=await import('/client-ownership.js');
  subject.db=await openChatDatabase('sequence-recovery-'+crypto.randomUUID());subject.writer=new WriterLease(subject.db);await subject.writer.acquire();
  const credentials=subject.state.credentials;
  await subject.change(state=>({...state,credentials,cursor:0,history_read_only:true,runs:[{id:'same-run',status:'RUNNING',text:'',last_output_seq:2}],pending:[{command_id:'accepted-original',client_seq:1,text:'original'}],audio_pending:[],played:{'same-run':2},discarded:{}}),{sessionId:null});
  window.head=4;window.streams=[];window.commandPosts=0;window.channelOpens=0;window.statuses=[];
  const encoder=new TextEncoder();window.pushEvent=event=>streams.at(-1).enqueue(encoder.encode('data: '+JSON.stringify(event)+'\n\n'));
  subject.accountHistoryRequest=async path=>path.endsWith('/agents')?{items:[]}:{server_seq:head,runs:[]};
  window.fetch=async(url,options={})=>{
   if(url.endsWith('/open')){channelOpens++;return Response.json({connection_epoch:channelOpens,expected_client_seq:2,accepted_command_ids:['accepted-original']});}
   if(url.includes('/events?'))return new Response(new ReadableStream({start(controller){streams.push(controller);options.signal.addEventListener('abort',()=>controller.close(),{once:true});}}),{headers:{'Content-Type':'text/event-stream'}});
   if(url.endsWith('/commands')){commandPosts++;throw new Error('accepted task must not be resubmitted');}
   if(url.endsWith('/ack'))return new Response(null,{status:204});throw new Error('unexpected fixture request');
  };
  subject.onError=error=>errors.push({message:error.message,code:error.code,recovery:error.recovery});subject.onStatus=status=>statuses.push(status);subject.onEvent=()=>{};
  subject.authRequired=false;subject.channelMode=true;subject.channelId='web';subject.channelDeviceId='fixture-device';subject.transport.connect_timeout_ms=5000;delete subject.openSocket;subject.openSocket();
 });
 await expect.poll(()=>page.evaluate(()=>subject.ready)).toBe(true);
 expect(await page.evaluate(()=>({cursor:subject.state.cursor,output:subject.state.runs[0].last_output_seq,pending:subject.state.pending,played:subject.state.played}))).toEqual({cursor:0,output:0,pending:[],played:{}});
 const initial=[{type:'run.created',server_seq:1,text:'original'},{type:'text.delta',server_seq:2,output_seq:1,text:'A'},{type:'text.delta',server_seq:3,output_seq:2,text:'B'},{type:'tool.started',server_seq:4}];
 for(const e of initial)await page.evaluate(event=>pushEvent({...event,run_id:'same-run'}),e);
 await expect.poll(()=>page.evaluate(()=>subject.state.cursor)).toBe(4);expect(await page.evaluate(()=>subject.state.runs[0].partial_text)).toBe('AB');expect(await page.evaluate(()=>errors)).toEqual([]);
 await page.evaluate(async()=>{await subject.change(state=>{state.runs[0].last_output_seq=99;return state;});head=7;pushEvent({type:'text.delta',run_id:'same-run',server_seq:5,output_seq:3,text:'C'});});
 await expect.poll(()=>page.evaluate(()=>channelOpens)).toBe(2);await expect.poll(()=>page.evaluate(()=>subject.ready)).toBe(true);
 for(const e of [...initial,{type:'text.delta',server_seq:5,output_seq:3,text:'C'},{type:'text.final',server_seq:6,text:'ABC'},{type:'generation.completed',server_seq:7}])await page.evaluate(event=>pushEvent({...event,run_id:'same-run'}),e);
 await expect.poll(()=>page.evaluate(()=>({cursor:subject.state.cursor,text:subject.state.runs[0].text,status:subject.state.runs[0].status}))).toEqual({cursor:7,text:'ABC',status:'COMPLETED'});
 expect(await page.evaluate(()=>commandPosts)).toBe(0);expect(await page.evaluate(()=>errors.length)).toBe(1);expect(await page.evaluate(()=>errors[0].recovery)).toBe('connection');expect(await page.evaluate(()=>subject.state.channel_replay_required)).toBe(false);expect(await page.evaluate(()=>subject.state.channel_replay_until)).toBeUndefined();
});
