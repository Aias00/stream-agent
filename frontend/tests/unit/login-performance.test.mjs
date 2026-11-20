import test from 'node:test';
import assert from 'node:assert/strict';
import {ConversationChannelSocket} from '../../src/browser/channel-transport.js';
import {DurableClient} from '../../src/browser/durable-client.js';
const deferred=()=>{let resolve;return {promise:new Promise(r=>resolve=r),resolve};};
const tick=()=>new Promise(r=>setTimeout(r,0));
test('composer readiness follows persisted channel preparation, not delayed journal headers; HTTP commands retain epoch',async()=>{
 const original=globalThis.fetch,prepared=deferred(),headers=deferred(),frames=[],calls=[];
 globalThis.fetch=async(path,options)=>{calls.push({path,body:options.body&&JSON.parse(options.body)});if(path.endsWith('/open'))return Response.json({connection_epoch:7,expected_client_seq:3});if(path.includes('/events?'))return headers.promise;if(path.endsWith('/commands'))return Response.json({type:'command.ack'});throw Error(path);};
 const socket=new ConversationChannelSocket({sessionId:'s',channel:'web',device:'d',token:()=> 'synthetic-token',pending:()=>[],cursor:()=>9,prepare:()=>prepared.promise,settled:async()=>{}});
 socket.onmessage=({data})=>frames.push(JSON.parse(data));
 try{
  await tick();const running=socket.start();await tick();assert.equal(frames.length,0);assert.equal(calls.length,1);
  prepared.resolve();await tick();assert.equal(frames[0].type,'session.ready');assert.equal(frames[0].journal_connecting,true);assert.match(calls[1].path,/after=9$/);
  await socket.submit({type:'text.submit',command_id:'unchanged-id',client_seq:3,text:'synthetic'});assert.equal(calls[2].body.connection_epoch,7);assert.equal(calls[2].body.command_id,'unchanged-id');
  socket.close();headers.resolve(new Response(''));await running;assert(!frames.some(x=>x.type==='channel.connected'));
 }finally{prepared.resolve();headers.resolve(new Response(''));socket.close();globalThis.fetch=original;}
});
test('closing during channel preparation cannot open a new event subscription or release sending',async()=>{
 const original=globalThis.fetch,gate=deferred(),frames=[],paths=[];
 globalThis.fetch=async path=>{paths.push(path);return Response.json({connection_epoch:7,expected_client_seq:1});};
 const socket=new ConversationChannelSocket({sessionId:'s',channel:'web',device:'d',pending:()=>[],cursor:()=>0,token:()=> 'synthetic',prepare:()=>gate.promise,settled:async()=>{}});socket.onmessage=({data})=>frames.push(data);
 try{await tick();const running=socket.start();await tick();socket.close();gate.resolve();await running;assert.equal(paths.length,1);assert.equal(frames.length,0);}finally{gate.resolve();socket.close();globalThis.fetch=original;}
});
test('a stalled journal still has its own deadline after sending becomes ready',async()=>{
 const original=globalThis.fetch,errors=[];
 globalThis.fetch=async(path,options)=>{if(path.endsWith('/open'))return Response.json({connection_epoch:1,expected_client_seq:1});return new Promise((resolve,reject)=>options.signal.addEventListener('abort',()=>reject(options.signal.reason),{once:true}));};
 const socket=new ConversationChannelSocket({sessionId:'s',channel:'web',device:'d',pending:()=>[],cursor:()=>0,token:()=> 'synthetic',prepare:async()=>{},settled:async()=>{},connectTimeout:20});socket.onerror=e=>errors.push(e.message);
 try{await tick();await socket.start().catch(()=>{});assert.equal(socket.readyState,3);assert.equal(errors.length,1);assert.match(errors[0],/事件流连接超时/);}finally{socket.close();globalThis.fetch=original;}
});
test('history callers share only an in-flight operation and a settled operation is never cached',async()=>{
 const client=new DurableClient({}),gates=[deferred(),deferred()];client.historyEnabled=true;client.db={};client.account={accountKey:'synthetic'};let calls=0;
 client.syncConversationPage=async(options,signal)=>{const index=calls++;assert(!signal.aborted);return gates[index].promise;};
 const first=client.syncConversations(),joined=client.syncConversations();assert.equal(first,joined);assert.equal(calls,1);gates[0].resolve();await first;
 const next=client.syncConversations();assert.notEqual(first,next);assert.equal(calls,2);gates[1].resolve();await next;
});
test('fresh canonical identity renewal invalidates pending history sharing even for the same owner',async()=>{
 const client=new DurableClient({onAccount(){}}),account={tenant:'fixture',user:'alice',accountKey:'a'.repeat(64),expiresAt:Date.now()+60000};
 client.account=account;client.identityToken='old-synthetic-token';client.historyEnabled=true;client.db={};const signals=[];
 client.syncConversationPage=(options,signal)=>{signals.push(signal);return new Promise((resolve,reject)=>signal.addEventListener('abort',()=>reject(signal.reason),{once:true}));};
 client.request=async()=>({response:{ok:true},data:{...account,expiresAt:Date.now()+60000}});
 const old=client.syncConversations();const rejected=assert.rejects(old,error=>error.name==='AbortError');
 try{await client.verifyAccount('new-synthetic-token',undefined,{sameOwner:true});await rejected;assert(signals[0].aborted);const next=client.syncConversations();assert.notEqual(next,old);assert(!signals[1].aborted);const finished=assert.rejects(next,error=>error.name==='AbortError');client.historyAbort.abort();await finished;}finally{clearTimeout(client.identityExpiry);client.historyAbort?.abort();}
});
test('a different history cursor is queued rather than mistaken for the same in-flight read',async()=>{
 const client=new DurableClient({}),gates=[deferred(),deferred()],calls=[];Object.assign(client,{historyEnabled:true,db:{},account:{accountKey:'synthetic'},historyCursor:'page-2'});
 client.syncConversationPage=async options=>{const index=calls.length;calls.push(options);return gates[index].promise;};
 const first=client.syncConversations(),more=client.syncConversations({more:true});assert.equal(calls.length,1);gates[0].resolve();await first;await tick();assert.deepEqual(calls,[{},{more:true}]);gates[1].resolve();await more;
});
test('programmatic routed submission cannot create a task before initial channel validation',async()=>{
 const {ChatController}=await import('../../src/browser/chat-controller.js');let callbacks,enqueued=0;
 const client={channelMode:true,authRequired:true,ready:false,connectionEpoch:null,state:{credentials:{session_id:'synthetic'},pending:[],runs:[]},canResolveRejected:()=>false,canDiscardRejected:()=>false,validateCommand(){},stop(){this.stopped=true;},enqueue:async()=>{enqueued++;},discardAudio:async()=>{}};
 const controller=new ChatController({createClient:handlers=>{callbacks=handlers;return client;}});callbacks.onAccount({tenant:'fixture',user:'alice',accountKey:'a'.repeat(64),expiresAt:Date.now()+60000});
 try{await assert.rejects(controller.submitRoutedText('retained draft'),/发送通道正在验证/);assert.equal(enqueued,0);client.connectionEpoch=7;await controller.submitRoutedText('offline draft after initial validation');assert.equal(enqueued,1);}finally{controller.stop();}
});
