import test from 'node:test';
import assert from 'node:assert/strict';
import {StreamAgentClient,validateCapacity,capacityFeedback} from '../dist/index.js';
const bucket=(resource,active,limit)=>({resource,active,limit,available:Math.max(0,limit-active),can_submit:active<limit});
const snapshot=()=>({protocol_version:'1',advisory:true,tasks:bucket('tasks',4,16),executions:bucket('executions',1,16),max_running:4,dispatch_available:0,retry_after_seconds:1});
test('capacity is a scoped read-only request and validates before use',async()=>{
 let calls=0;
 const client=new StreamAgentClient({origin:'https://agent.example',apiKey:'test',fetch:async(url,options)=>{calls++;assert.equal(url,'https://agent.example/api/v1/capacity');assert.equal(options.method,'GET');assert.equal(options.headers['X-Agent-Tenant'],'team');return Response.json(snapshot());}});
 assert.equal((await client.capacity({tenant:'team',subject:'user'})).dispatch_available,0);
 await assert.rejects(client.requestJson('/api/v1/capacity',{tenant:'team',subject:'user'},{body:{},idempotencyKey:'write'}));assert.equal(calls,1);
 assert.throws(()=>validateCapacity({...snapshot(),dispatch_available:5}));
});
test('nonretryable storage quota does not trigger automatic retries',async()=>{
 let calls=0;const client=new StreamAgentClient({origin:'https://agent.example',apiKey:'test',fetch:async()=>{calls++;return Response.json({code:'WORK_STORAGE_LIMITED',retryable:false},{status:429});}});
 await assert.rejects(client.capacity(null),e=>e.retryable===false && e.reason==='WORK_STORAGE_LIMITED');assert.equal(calls,1);
});
test('feedback is bounded, sanitized and preserves caller retry advice',async()=>{
 const feedback=await capacityFeedback(Response.json({code:'QUEUE_LIMITED',retryable:true,retry_after_seconds:30},{status:429}));assert.equal(feedback.retryAfterMs,30000);
 const large=await capacityFeedback(new Response('x'.repeat(9000),{status:503,headers:{'Retry-After':'2'}}));assert.equal(large.retryAfterMs,2000);assert.equal(large.reason,undefined);
});
