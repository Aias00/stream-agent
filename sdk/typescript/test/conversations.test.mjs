import test from 'node:test';
import assert from 'node:assert/strict';
import {StreamAgentClient, validateConversation} from '../dist/index.js';
const id='11111111-1111-4111-8111-111111111111',turn='22222222-2222-4222-8222-222222222222';
const identity={tenant:'household',subject:'person'};
test('conversation methods preserve identity, route, original idempotency key and task allowlist',async()=>{
 const seen=[];
 const client=new StreamAgentClient({origin:'https://agent.invalid',apiKey:'private-key',fetch:async(url,opts)=>{seen.push([url,opts]);const path=new URL(url).pathname;
 const data=path.endsWith('/turns')?{turn_id:turn,run_id:turn,status:'CREATED',replayed:false}:path.endsWith('/cancel')?{turn_id:turn,status:'CANCELLED'}:path.endsWith('/'+turn)?{turn_id:turn,run_id:turn,status:'COMPLETED',output_text:'hello'}:{id,status:'OPEN',capability_id:'chat',capability_version:'1',expires_at:1793834695512,event_cursor:0,turns:[]};
 return new Response(JSON.stringify(data),{headers:{'content-type':'application/json'}});}});
 await client.createConversation('chat','1',identity,'create');
 await client.submitConversationTurn(id,'hello',identity,'turn');
 await client.getConversationTurn(id,turn,identity);
 await client.cancelConversationTurn(id,turn,identity);
 await client.closeConversation(id,identity);
 assert.deepEqual(seen.map(([url])=>new URL(url).pathname),['/api/v1/conversations',`/api/v1/conversations/${id}/turns`,`/api/v1/conversations/${id}/turns/${turn}`,`/api/v1/conversations/${id}/turns/${turn}/cancel`,`/api/v1/conversations/${id}/close`]);
 assert.deepEqual(seen.map(([,o])=>o.method),['POST','POST','GET','POST','POST']);
 assert.equal(seen[1][1].headers['Idempotency-Key'],'turn');
 for(const [,opts] of seen){assert.equal(opts.headers['X-Agent-Tenant'],'household');assert.equal(opts.headers['X-Agent-Subject'],'person');assert.equal(opts.headers['X-API-Key'],'private-key');assert.equal(opts.redirect,'error');}
 await assert.rejects(()=>client.requestJson('/api/v1/conversations',identity));
 await assert.rejects(()=>client.getConversation('../tasks',identity));
 await assert.rejects(()=>client.createConversation('chat','1',null,'key'));
});
test('conversation SSE uses its own cursor and does not request task preview',async()=>{
 let request;
 const client=new StreamAgentClient({origin:'https://agent.invalid',apiKey:'key',fetch:async(url,opts)=>{request=[url,opts];return new Response('id: '+id+':1\nevent: run.created\ndata: {}\n\n',{headers:{'content-type':'text/event-stream'}});}});
 const response=await client.openConversationEvents(id,identity,id+':1',new AbortController().signal);
 assert.equal(request[0],`https://agent.invalid/api/v1/conversations/${id}/events`);assert.equal(request[1].headers['Last-Event-ID'],id+':1');await response.body.cancel();
 await assert.rejects(()=>client.openConversationEvents(id,identity,turn+':1',new AbortController().signal));
});

test('conversation binding validation rejects a foreign receipt',()=>{assert.throws(()=>validateConversation({id:turn,status:'OPEN',capability_id:'chat',capability_version:'1',expires_at:123,event_cursor:0,turns:[]},id));});

test('extension transport allows only conversation resources and preserves explicit methods',async()=>{
 const seen=[];const client=new StreamAgentClient({origin:'https://agent.invalid',apiKey:'key',fetch:async(url,opts)=>{seen.push([url,opts]);return new Response('{}',{headers:{'content-type':'application/json'}});}});
 await client.conversationRequest('GET',`/api/v1/conversations/${id}/inputs/${turn}`,identity);
 await client.conversationRequest('POST',`/api/v1/conversations/${id}/operations`,identity,{body:{connection_id:'tickets'},idempotencyKey:'prepare'});
 await client.conversationRequest('PUT',`/api/v1/conversations/${id}/user-memory/drink`,identity,{body:{text:'tea',expected_version:0},idempotencyKey:'write'});
 await client.conversationRequest('DELETE',`/api/v1/conversations/${id}/user-memory/drink?expected_version=1`,identity);
 await client.conversationRequest('POST',`/api/v1/conversations/${id}/deliveries/${turn}/ack`,identity);
 assert.deepEqual(seen.map(([,o])=>o.method),['GET','POST','PUT','DELETE','POST']);
 for(const bad of [`/api/v1/tasks/${id}`,`/api/v1/conversations/${id}/../tasks`, `/api/v1/conversations/${id}/user-memory/drink?expected_version=1&url=https://evil.invalid`])await assert.rejects(()=>client.conversationRequest('DELETE',bad,identity));
 await assert.rejects(()=>client.conversationRequest('PUT',`/api/v1/conversations/${id}/operations`,identity,{body:{},idempotencyKey:'bad'}));
});


test('persisted ASR submission keeps original end key without requiring another audio body',async()=>{
 let request;const client=new StreamAgentClient({origin:'https://agent.invalid',apiKey:'key',fetch:async(url,opts)=>{request=[url,opts];return new Response(JSON.stringify({turn_id:turn,run_id:turn,status:'CREATED',replayed:true}),{headers:{'content-type':'application/json'}});}});
 const receipt=await client.submitConversationInput(id,turn,identity,'original-end');assert.equal(receipt.replayed,true);assert.equal(request[0],`https://agent.invalid/api/v1/conversations/${id}/inputs/${turn}/submit`);assert.equal(request[1].method,'POST');assert.equal(request[1].headers['Idempotency-Key'],'original-end');assert.equal(request[1].body,undefined);
 await assert.rejects(()=>client.conversationRequest('POST',`/api/v1/conversations/${id}/close`,identity,{idempotencyKey:'forbidden'}));
});
