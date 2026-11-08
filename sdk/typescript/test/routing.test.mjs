import test from 'node:test';import assert from 'node:assert/strict';
import {StreamAgentClient,validateRouteReceipt} from '../dist/index.js';
const id='12345678-1234-1234-1234-123456789abc',task='22345678-1234-1234-1234-123456789abc';
const selected={outcome:'SELECTED',source:'RULE',target:{id:'review',version:'1'},ruleIds:['pr'],reason:'TARGET_SELECTED',missingFields:[]};
const receipt=()=>({id,policy_id:'main',policy_version:'1',policy_hash:'a'.repeat(64),binding_revision:1,mode:'ACTIVE',decision:selected,proposal:selected,duration_ms:2,created_at:1,task_id:task,links:{task:'/api/v3/tasks/'+task,events:'/api/v3/tasks/'+task+'/events',result:'/api/v3/tasks/'+task+'/result'}});
test('routing has a dedicated scoped transport and preview does not need an idempotency key',async()=>{
 const calls=[];const client=new StreamAgentClient({origin:'https://agent.test',apiKey:'test',fetch:async(url,options)=>{calls.push({url,options});return Response.json(receipt());}});const identity={tenant:'team',subject:'alice'};
 await client.previewRoute({task_type:'review',text:'/review'},identity);assert.equal(calls[0].options.headers['Idempotency-Key'],undefined);assert.equal(calls[0].options.headers['X-Agent-Subject'],'alice');
 await client.dispatchRoute({text:'/review'},identity,'stable-key');assert.equal(calls[1].options.headers['Idempotency-Key'],'stable-key');assert.equal(calls[1].options.redirect,'error');
 await client.routeDecision(id,identity);assert.equal(calls[2].options.method,'GET');assert.equal(calls[2].url,'https://agent.test/api/v3/routes/decisions/'+id);
 await assert.rejects(client.requestJson('/api/v3/routes/dispatch',identity,{body:{text:'x'},idempotencyKey:'key'}));await assert.rejects(client.routeDecision('../other',identity));assert.equal(calls.length,3);
});
test('uncertain dispatch retries keep the same key and cannot return a foreign result URL',async()=>{
 let attempts=0;const client=new StreamAgentClient({origin:'https://agent.test',apiKey:'test',fetch:async(url,options)=>{assert.equal(options.headers['Idempotency-Key'],'stable');if(!attempts++)throw new TypeError('network');return Response.json(receipt());}});
 assert.equal((await client.dispatchRoute({text:'/review'},null,'stable')).id,id);assert.equal(attempts,2);
 assert.throws(()=>validateRouteReceipt({...receipt(),links:{...receipt().links,result:'https://foreign.test'}}));assert.throws(()=>validateRouteReceipt({...receipt(),task_id:undefined}));
});
test('clarification is a valid receipt with no task to execute',()=>{
 const decision={...selected,outcome:'NEEDS_INPUT',missingFields:['repository']};const value={...receipt(),decision};delete value.task_id;delete value.links;assert.equal(validateRouteReceipt(value).decision.outcome,'NEEDS_INPUT');
 assert.throws(()=>validateRouteReceipt({...value,task_id:task}));
});
