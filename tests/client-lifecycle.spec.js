import {test,expect} from '@playwright/test';
import http from 'node:http';
import {readFileSync} from 'node:fs';

let server,origin;
test.beforeAll(async()=>{
  server=http.createServer((request,response)=>{
    if(request.url==='/durable-client.js'){response.writeHead(200,{'Content-Type':'text/javascript'});response.end(readFileSync('src/main/resources/static/durable-client.js'));return;}
    if(request.url==='/client-ownership.js'){response.writeHead(200,{'Content-Type':'text/javascript'});response.end(readFileSync('src/main/resources/static/client-ownership.js'));return;}
    if(request.url==='/api/config'){response.writeHead(200,{'Content-Type':'application/json'});response.end(JSON.stringify({auth_required:true,transport:{connect_timeout_ms:150}}));return;}
    if(request.url==='/api/sessions'){request.resume();response.writeHead(200,{'Content-Type':'application/json'});response.end(JSON.stringify({session_id:'fixture-session',resume_token:'fixture-capability',client_stream_id:'fixture-stream'}));return;}
    if(request.url==='/hanging-json'){response.writeHead(200,{'Content-Type':'application/json'});response.write('{');return;}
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
    subject.transport.connect_timeout_ms=150;subject.authRequired=true;
    subject.state={credentials:{session_id:'fixture-session',resume_token:'fixture-capability',client_stream_id:'fixture-stream'},pending:[{command_id:'keep-this-id',client_seq:1,text:'queued'}]};
    subject.openSocket=()=>opens++;
  });
}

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

test('login waiting has no HTTP deadline and a hanging identity refresh retries',async({page})=>{
  await subject(page);let refreshes=0;
  await page.route('**/api/sessions/fixture-session',route=>route.fulfill({status:401,contentType:'application/json',body:'{}'}));
  await page.route('**/api/sessions/fixture-session/identity',route=>{refreshes++;if(refreshes===1)return;return route.fulfill({status:200,contentType:'application/json',body:'{}'});});
  await page.evaluate(()=>{subject.authenticate=async()=>{if(window.loginSupplied)return 'fixture-token';return new Promise(resolve=>{window.finishLogin=()=>{window.loginSupplied=true;resolve('fixture-token');};});};subject.connect();});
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
  expect(await page.evaluate(()=>({opens,errors,checking:subject.identityCheck,requests:subject.httpControllers.size}))).toEqual({opens:1,errors:[],checking:false,requests:0});
  await page.evaluate(()=>{window.stopping=subject.connect();});await expect.poll(()=>checks).toBe(3);
  await page.evaluate(async()=>{subject.stop();await stopping;});
  expect(await page.evaluate(()=>({opens,errors,checking:subject.identityCheck,requests:subject.httpControllers.size}))).toEqual({opens:1,errors:[],checking:false,requests:0});
  await page.waitForTimeout(1100);expect(checks).toBe(3);
});

test('an initial login resolving after writer takeover cannot create a session',async({page})=>{
  await subject(page);let creates=0;
  page.on('request',request=>{if(request.method()==='POST' && request.url()===origin+'/api/sessions')creates++;});
  await page.evaluate(()=>{
    subject.authenticate=()=>new Promise(resolve=>{window.finishLogin=resolve;});
    window.starting=subject.start().catch(error=>errors.push({name:error.name,message:error.message}));
  });
  await expect.poll(()=>page.evaluate(()=>typeof finishLogin)).toBe('function');
  await page.evaluate(async()=>{
    const {WriterLease}=await import('/client-ownership.js');
    const replacementDB=await new Promise((resolve,reject)=>{const open=indexedDB.open('stream-agent-v2',2);open.onsuccess=()=>resolve(open.result);open.onerror=()=>reject(open.error);});
    await new Promise((resolve,reject)=>{
      const tx=replacementDB.transaction('state','readwrite'),store=tx.objectStore('state'),get=store.get('writer-lock');
      get.onsuccess=()=>store.put({...get.result,expiresAt:Date.now()-1},'writer-lock');
      tx.oncomplete=resolve;tx.onabort=()=>reject(tx.error);
    });
    // Model the suspended old page's deadline expiring while authentication
    // waits; do not run its renewal callback before resolving the login.
    subject.writer.expiresAt=Date.now()-1;
    window.replacementLease=new WriterLease(replacementDB);await replacementLease.acquire();
    window.replacementDB=replacementDB;
    finishLogin('fixture-token');await starting;
  });
  expect(creates).toBe(0);expect(await page.evaluate(()=>opens)).toBe(0);
  expect(await page.evaluate(()=>new Promise(resolve=>{
    const tx=replacementDB.transaction('state'),get=tx.objectStore('state').get('writer-lock');
    get.onsuccess=()=>resolve(get.result.owner===replacementLease.owner);
  }))).toBe(true);
  await page.evaluate(async()=>{await replacementLease.release();replacementDB.close();});
});
