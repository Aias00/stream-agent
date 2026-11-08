import test from 'node:test';
import assert from 'node:assert/strict';
import {ConversationChannelSocket} from '../../src/main/resources/static/channel-transport.js';
test('SSE waits for persisted event consumption and closes only its own stream',async()=>{
 const original=globalThis.fetch;let release,consumed=false;const gate=new Promise(r=>release=r);let opened=false;
 globalThis.fetch=async(url,options)=>{if(url.endsWith('/open'))return Response.json({connection_epoch:7,expected_client_seq:1});assert.match(url,/channels\/voice\/devices\/phone\/events/);opened=true;return new Response(new ReadableStream({start(controller){controller.enqueue(new TextEncoder().encode('data: {"type":"text.delta","server_seq":1}\n\ndata: {"type":"text.delta","server_seq":2}\n\n'));}}));};
 const frames=[];let blocked=false;const socket=new ConversationChannelSocket({sessionId:'session',channel:'voice',device:'phone',token:()=> 'private',pending:()=>[],cursor:()=>0,prepare:async()=>{},settled:async()=>{if(blocked){await gate;consumed=true;}}});
 socket.onmessage=({data})=>{const value=JSON.parse(data);frames.push(value);if(value.server_seq===1)blocked=true;};
 try{await new Promise(r=>queueMicrotask(r));const running=socket.start();await new Promise(r=>setTimeout(r,10));assert(opened);assert.deepEqual(frames.filter(x=>x.server_seq).map(x=>x.server_seq),[1]);release();await new Promise(r=>setTimeout(r,10));assert(consumed);assert.deepEqual(frames.filter(x=>x.server_seq).map(x=>x.server_seq),[1,2]);socket.close();void running;}finally{release();socket.close();globalThis.fetch=original;}
});
test('independent channels encode their own route and bounded recording',async()=>{
 const make=channel=>new ConversationChannelSocket({sessionId:'same',channel,device:'same-device',cursor:()=>0});const web=make('web'),voice=make('voice');await new Promise(r=>queueMicrotask(r));assert.notEqual(web.base,voice.base);web.send(new ArrayBuffer(960000));assert.throws(()=>web.send(new ArrayBuffer(2)),/录音过长/);assert.equal(voice.audioBytes,0);web.close();assert.equal(voice.readyState,1);voice.close();
});
