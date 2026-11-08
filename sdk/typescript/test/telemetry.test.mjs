import test from 'node:test';
import assert from 'node:assert/strict';
import {ClientTiming} from '../dist/index.js';

test('client TTFT, terminal receipt and committed business result use distinct monotonic boundaries',()=>{
 let now=100;const timing=new ClientTiming({requestStartedAt:0},'initial',()=>now);
 timing.received('task.running',{status:'RUNNING'});timing.received('task.preview',{delta:''});
 now=250;timing.received('task.preview',{delta:'公开正文'});now=400;timing.received('task.completed',{});
 now=450;timing.committed('COMPLETED');now=500;const result=timing.finish('COMPLETED');
 assert.equal(result.basis,'request');assert.equal(result.first_content_ms,250);assert.equal(result.terminal_received_ms,400);assert.equal(result.business_commit_ms,450);assert.equal(result.elapsed_ms,500);
 assert.equal(timing.finish('COMPLETED'),undefined);assert.equal(JSON.stringify(result).includes('公开正文'),false);
});
test('replay and observation cancellation never invent first content or task cancellation',()=>{
 let now=100;const timing=new ClientTiming({},'replay',()=>now);now=500;
 const result=timing.finish('RUNNING',true);assert.equal(result.basis,'observation');assert.equal(result.mode,'replay');assert.equal(result.outcome,'observation_cancelled');assert.equal(result.first_content_ms,null);assert.equal(result.business_commit_ms,null);
 assert.throws(()=>new ClientTiming({requestStartedAt:1000},'initial',()=>100),{code:'INVALID_CONFIGURATION'});
});
