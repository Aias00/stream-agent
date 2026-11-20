import test from 'node:test';import assert from 'node:assert/strict';import {compileComponents} from '../compile-components.mjs';
const {module:session}=await compileComponents('unified-session');
test('login returns to the same allowed task and rejects external or malformed return targets',()=>{
 const original=globalThis.location;try{for(const [target,expected] of [['/admin/?section=accounts','/admin/?section=accounts'],['/?workspace=tasks','/?workspace=tasks'],['/business/reviews','/business/reviews'],['//other.test/admin',null],['https://other.test/admin',null],['http://[invalid',null],['/unexpected-task',null]]){globalThis.location={origin:'https://fixture.test',search:'?returnTo='+encodeURIComponent(target)};assert.equal(session.safeReturnTo(),expected);}}finally{globalThis.location=original;}
});
test('two session consumers share only the in-flight GET and one aborted consumer cannot cancel the other',async()=>{
 const originalFetch=globalThis.fetch,originalWindow=globalThis.window;let resolve,calls=0;globalThis.window={setTimeout};globalThis.fetch=()=>{calls++;return new Promise(r=>resolve=r);};
 try{const abort=new AbortController(),one=session.accountSessionFetch(abort.signal),two=session.accountSessionFetch();assert.equal(calls,1);abort.abort();resolve(Response.json({authenticated:false}));await assert.rejects(one,{name:'AbortError'});assert.deepEqual(await two,{authenticated:false});const fresh=session.accountSessionFetch();assert.equal(calls,2);resolve(Response.json({authenticated:false}));await fresh;}finally{globalThis.fetch=originalFetch;globalThis.window=originalWindow;}
});
test('authority invalidation is emitted for owner/authority loss, while an unchanged refresh keeps dialogs intact',async()=>{
 const originalFetch=globalThis.fetch,originalWindow=globalThis.window,events=[];globalThis.window={setTimeout,dispatchEvent:e=>events.push(e.type)};const profile={authenticated:true,accountKey:'synthetic-owner',uiRole:'administrator',csrfToken:'synthetic-csrf',capabilities:{platformManagement:true,businessWorkspace:true}};globalThis.fetch=async()=>Response.json(profile);
 try{await session.accountSessionFetch();assert.deepEqual(events,['stream-agent-account-invalidated']);await session.accountSessionFetch();assert.equal(events.length,1);session.clearAccountSession();assert.deepEqual(events,['stream-agent-account-invalidated','stream-agent-account-invalidated']);}finally{globalThis.fetch=originalFetch;globalThis.window=originalWindow;}
});
