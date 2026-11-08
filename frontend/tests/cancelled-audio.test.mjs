import test from 'node:test';
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {readFile} from 'node:fs/promises';
import {chromium} from '@playwright/test';

// Real IndexedDB transactions and production browser modules; no backend or audio device.
async function withClient(run) {
  const modules=new Set(['durable-client.js','chat-controller.js','client-ownership.js','account-storage.js','channel-transport.js']);
  const server=createServer(async(request,response)=>{
    const name=request.url.slice(1);
    if(request.url==='/'){response.setHeader('Content-Type','text/html');response.end('<!doctype html><title>Audio cancellation regression</title>');return;}
    if(!modules.has(name)){response.writeHead(404).end();return;}
    response.setHeader('Content-Type','text/javascript');
    response.end(await readFile(new URL(`../../src/main/resources/static/${name}`,import.meta.url)));
  });
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  let browser;
  try {
    browser=await chromium.launch({headless:true});const page=await browser.newPage();
    await page.goto(`http://127.0.0.1:${server.address().port}/`);
    await page.evaluate(async()=>{
      const {DurableClient}=await import('/durable-client.js');
      const {createChatController}=await import('/chat-controller.js');
      const {openChatDatabase}=await import('/account-storage.js');
      const {WriterLease}=await import('/client-ownership.js');
      class Socket {static OPEN=1;readyState=1;bufferedAmount=0;sent=[];send(value){this.sent.push(JSON.parse(value));}close(){this.readyState=3;}}
      window.WebSocket=Socket;
      const f=window.fixture={onEvents:0,errors:[],scheduled:0,reads:[]};
      f.controller=createChatController({createClient:handlers=>{
        const onEvent=handlers.onEvent;
        handlers.onEvent=event=>{f.onEvents++;return onEvent(event);};
        handlers.onError=error=>f.errors.push(error.message);
        return f.client=new DurableClient(handlers);
      }});
      f.db=await openChatDatabase('cancelled-audio-test');f.client.db=f.db;
      f.client.writer=new WriterLease(f.db);await f.client.writer.acquire();
      await f.client.change((state,tx)=>{
        const audio_pending=[{session_id:'session',seq:1,generation:'cancelled-run',output_seq:1,length:2},
          {session_id:'session',seq:2,generation:'other-run',output_seq:1,length:2}];
        for(const meta of audio_pending)tx.objectStore('audio').put({...meta,bytes:new ArrayBuffer(2)},['session',meta.seq]);
        return {...state,credentials:{session_id:'session'},cursor:2,audio_pending,
          runs:[{id:'cancelled-run',status:'RUNNING',last_output_seq:1},{id:'other-run',status:'RUNNING',last_output_seq:1}]};
      });
      f.commit=f.client.change.bind(f.client);
      f.cancel={type:'generation.cancelled',run_id:'cancelled-run',generation_id:'cancelled-run',server_seq:3,output_seq:0};
      f.read=()=>new Promise((resolve,reject)=>{
        const tx=f.db.transaction(['state','audio']);const state=tx.objectStore('state').get('session'),audio=tx.objectStore('audio').getAllKeys();
        tx.oncomplete=()=>resolve({state:state.result,audio:audio.result});tx.onerror=()=>reject(tx.error);
      });
      f.deliver=async event=>{f.client.ws.onmessage({data:JSON.stringify(event)});await f.client.chain;f.client.clearTimers();};
      f.playback=()=>{
        f.controller._playbackContext={state:'running',currentTime:0,
          createBuffer:()=>({getChannelData:()=>new Float32Array(1),duration:.1}),
          createBufferSource:()=>({connect(){},disconnect(){},start(){f.scheduled++;},stop(){}})};
      };
      f.client.openSocket();
      f.cleanup=async()=>{f.client.clearTimers();f.controller._clearPlayback();await f.client.writer.release();f.db.close();};
    });
    await run(page);
    await page.evaluate(()=>fixture.cleanup());
  } finally {await browser?.close();await new Promise(resolve=>server.close(resolve));}
}

test('cancel cursor and PCM deletion survive disconnect after commit and database reopen',async()=>withClient(async page=>{
  const result=await page.evaluate(async()=>{
    const f=fixture;
    f.client.change=async(...args)=>{const state=await f.commit(...args);f.client.ws=null;return state;};
    await f.deliver(f.cancel);
    const committed=await f.read();
    f.client.change=f.commit;f.client.openSocket();
    const socket=f.client.ws;await f.deliver({type:'session.ready',expected_client_seq:1,connection_epoch:1});
    const discardAck=socket.sent.some(event=>event.type==='playback.ack' && event.generation_id==='cancelled-run' && event.discarded===true);
    f.db.close();const {openChatDatabase}=await import('/account-storage.js');
    f.db=await openChatDatabase('cancelled-audio-test');f.client.db=f.db;f.client.writer.db=f.db;
    const reopened=await f.read();f.client.state=reopened.state;
    const audio=f.client.audio.bind(f.client);f.client.audio=seq=>{f.reads.push(seq);return audio(seq);};
    f.playback();await f.controller._pumpPlayback();
    return {cursor:committed.state.cursor,status:committed.state.runs[0].status,discarded:committed.state.discarded['cancelled-run'],
      pending:committed.state.audio_pending.map(meta=>meta.generation),audioKeys:reopened.audio,onEvents:f.onEvents,discardAck,reads:f.reads,scheduled:f.scheduled};
  });
  assert.deepEqual(result,{cursor:3,status:'CANCELLED',discarded:true,pending:['other-run'],audioKeys:[['session',2]],onEvents:0,discardAck:true,reads:[2],scheduled:1});
}));

test('failed cancellation transaction preserves both cursor and audio for replay',async()=>withClient(async page=>{
  const result=await page.evaluate(async()=>{
    const f=fixture;f.client.reconnect=()=>{};
    f.client.change=(update,options)=>f.commit((state,tx)=>{
      const result=update(state,tx);
      tx.objectStore('state').put(()=>{},'cannot-clone'); // Abort through the real change() error path.
      return result;
    },options);
    await f.deliver(f.cancel);const beforeReplay=await f.read();
    f.client.change=f.commit;await f.deliver(f.cancel);const afterReplay=await f.read();
    return {before:{cursor:beforeReplay.state.cursor,status:beforeReplay.state.runs[0].status,audio:beforeReplay.audio,discarded:beforeReplay.state.discarded},
      after:{cursor:afterReplay.state.cursor,audio:afterReplay.audio},errors:f.errors.length,onEvents:f.onEvents};
  });
  assert.deepEqual(result,{before:{cursor:2,status:'RUNNING',audio:[['session',1],['session',2]],discarded:{}},after:{cursor:3,audio:[['session',2]]},errors:1,onEvents:1});
}));

test('a cancellation recovered only from the task snapshot also discards PCM atomically',async()=>withClient(async page=>{
  const result=await page.evaluate(async()=>{
    const f=fixture;
    await f.deliver({type:'recovery.gap',state:{server_seq:8,runs:[{run_id:'cancelled-run',status:'CANCELLED',output_seq:1}]}});
    const stored=await f.read();
    return {cursor:stored.state.cursor,discarded:stored.state.discarded['cancelled-run'],audio:stored.audio,pending:stored.state.audio_pending.map(meta=>meta.generation)};
  });
  assert.deepEqual(result,{cursor:8,discarded:true,audio:[['session',2]],pending:['other-run']});
}));

test('playback checks durable cancellation before and after reading audio',async()=>withClient(async page=>{
  const result=await page.evaluate(async()=>{
    const f=fixture;f.playback();f.client.state.audio_pending=f.client.state.audio_pending.slice(0,1);
    f.client.state.runs[0].status='CANCELLED';
    f.client.audio=async()=>{f.reads.push(1);return {bytes:new ArrayBuffer(2),length:2};};
    await f.controller._pumpPlayback();
    const skippedBeforeRead=f.reads.length===0;
    f.client.state.runs[0].status='RUNNING';let finishRead;
    f.client.audio=()=>new Promise(resolve=>{finishRead=resolve;});
    const pumping=f.controller._pumpPlayback();
    f.client.state.discarded['cancelled-run']=true;finishRead(undefined);await pumping;
    return {skippedBeforeRead,scheduled:f.scheduled,errors:f.controller._errors.length};
  });
  assert.deepEqual(result,{skippedBeforeRead:true,scheduled:0,errors:0});
}));

test('history rebuild skips replayed audio and still admits new audio from the same Run',async()=>withClient(async page=>{
 const result=await page.evaluate(async()=>{
  const f=fixture;const run='12345678-1234-1234-1234-123456789abc';let callbacks=0;f.client.onAudio=()=>callbacks++;
  await f.commit((state,tx)=>{for(const meta of state.audio_pending)tx.objectStore('audio').delete(['session',meta.seq]);state.audio_pending=[];state.runs=[{id:run,status:'RUNNING',last_output_seq:0}];state.channel_replay_until=3;return state;});
  const {ConversationChannelSocket}=await import('/channel-transport.js');const adapter=new ConversationChannelSocket({cursor:()=>0});
  const frame=(seq,output)=>adapter.audioPacket({generation_id:run,event_id:'22345678-1234-1234-1234-123456789abc',audio_base64:'AQI=',server_seq:seq,output_seq:output});
  await f.client.receiveAudio(frame(3,1));const historical=await f.read();const before=callbacks;
  await f.client.receiveAudio(frame(4,2));const live=await f.read();adapter.close();
  return {historical:{cursor:historical.state.cursor,audio:historical.audio,replay:historical.state.channel_replay_until,callbacks:before},live:{cursor:live.state.cursor,audio:live.audio,callbacks,output:live.state.runs[0].last_output_seq}};
 });
 assert.deepEqual(result,{historical:{cursor:3,audio:[],replay:undefined,callbacks:0},live:{cursor:4,audio:[['session',4]],callbacks:1,output:2}});
}));
